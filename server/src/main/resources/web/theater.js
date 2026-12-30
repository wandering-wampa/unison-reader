import { openTitle, quickRequest, mountInbox } from './theater-extras.js?v=5';

// Preview Theater browse surface. All artwork and data come from the signed-in server.
const route = (page, id) => `#/watch/${page}/${encodeURIComponent(id)}`;
const titleOf = item => item.kind === 'episode' && item.showTitle ? item.showTitle : item.title || 'Untitled';
const listId = item => item.kind === 'episode' ? item.showId || item.id : item.id;
const detailHref = item => route('item', item.kind === 'episode' && item.showId ? item.showId : item.id);
const progressOf = item => Math.max(0, Math.min(100, Number(item.percent) || 0));
const isSeries = item => item.kind === 'show';
const isTv = item => ['show', 'episode', 'tv'].includes(item.kind);

function el(tag, attrs = {}, ...children) {
  const node = document.createElement(tag);
  for (const [key, value] of Object.entries(attrs)) {
    if (value === false || value == null) continue;
    if (key === 'class') node.className = value;
    else if (key.startsWith('on') && typeof value === 'function') node.addEventListener(key.slice(2), value);
    else node.setAttribute(key, value === true ? '' : String(value));
  }
  for (const child of children.flat(Infinity)) {
    if (child !== false && child != null) node.append(child instanceof Node ? child : document.createTextNode(String(child)));
  }
  return node;
}

function icon(name) {
  const paths = {
    play: 'M8 5v14l11-7z', plus: 'M12 5v14M5 12h14', check: 'm5 12 4 4L19 6',
    left: 'm14 5-7 7 7 7', right: 'm10 5 7 7-7 7', search: 'm16 16 5 5M18 10a8 8 0 1 1-16 0 8 8 0 0 1 16 0',
    info: 'M12 11v6M12 7h.01M22 12a10 10 0 1 1-20 0 10 10 0 0 1 20 0',
    close: 'm6 6 12 12M6 18 18 6', user: 'M20 21v-2a7 7 0 0 0-14 0v2M16 7a4 4 0 1 1-8 0 4 4 0 0 1 8 0',
  };
  const svg = document.createElementNS('http://www.w3.org/2000/svg', 'svg');
  svg.setAttribute('viewBox', '0 0 24 24');
  svg.setAttribute('aria-hidden', 'true');
  svg.setAttribute('focusable', 'false');
  const path = document.createElementNS(svg.namespaceURI, 'path');
  path.setAttribute('d', paths[name] || paths.info);
  path.setAttribute('fill', name === 'play' ? 'currentColor' : 'none');
  path.setAttribute('stroke', 'currentColor');
  path.setAttribute('stroke-width', '1.7');
  path.setAttribute('stroke-linecap', 'round');
  path.setAttribute('stroke-linejoin', 'round');
  svg.append(path);
  return svg;
}

function duration(ms) {
  const minutes = Math.round(Math.max(0, Number(ms) || 0) / 60000);
  return minutes < 60 ? `${minutes} min` : `${Math.floor(minutes / 60)}h${minutes % 60 ? ` ${minutes % 60}m` : ''}`;
}

function meta(item) {
  return [item.year > 0 ? item.year : null,
    item.contentRating || null, Number(item.score || item.rating) > 0 ? `★ ${item.score || item.rating}` : null,
    isSeries(item) ? (item.seasonCount ? `${item.seasonCount} season${item.seasonCount === 1 ? '' : 's'}` : 'TV series')
      : item.kind === 'episode' ? [item.seasonNum != null ? `S${item.seasonNum}` : '', item.episodeNum != null ? `E${item.episodeNum}` : ''].filter(Boolean).join(' · ') || 'Episode'
        : item.durationMs > 0 ? duration(item.durationMs) : 'Movie',
    item.badge || null].filter(Boolean);
}

function primaryAction(item) {
  if (isSeries(item)) return item.resumeId
    ? { href: route('play', item.resumeId) + `?start=${Math.max(0, Number(item.resumeMs) || 0)}`, label: item.resumeLabel || (item.resumeMs > 0 ? 'Resume' : 'Play next episode'), icon: 'play' }
    : { href: detailHref(item), label: 'Browse episodes', icon: 'play' };
  const resume = !item.watched && (item.positionMs > 0 || progressOf(item) > 0);
  return { href: route('play', item.id) + (resume ? `?start=${Math.max(0, Number(item.positionMs) || 0)}` : ''),
    label: resume ? 'Resume' : 'Play', icon: 'play' };
}

// Refuse external artwork: preview assets must remain same-origin and cookie-authenticated.
function artwork(url) {
  if (!url || typeof url !== 'string') return null;
  try {
    const parsed = new URL(url, location.href);
    return parsed.origin === location.origin && ['http:', 'https:'].includes(parsed.protocol) ? parsed.href : null;
  } catch { return null; }
}

function picture(item, wide = false, eager = false) {
  const frame = el('div', { class: `t-art${wide ? ' t-art-wide' : ''}` });
  frame.append(el('div', { class: 't-art-fallback', 'aria-hidden': 'true' },
    el('span', { class: 't-art-monogram' }, (titleOf(item).match(/[\p{L}\p{N}]/u) || ['U'])[0]),
    el('span', { class: 't-art-name' }, titleOf(item))));
  const paths = wide ? [item.backdrop, item.still, item.poster] : [item.poster, item.backdrop, item.still];
  const sources = [...new Set(paths.map(path => artwork(path)).filter(Boolean))];
  if (sources.length) frame.append(el('img', { alt: '', loading: eager ? 'eager' : 'lazy', decoding: 'async',
    onerror: event => {
      if (sources.length) event.currentTarget.src = sources.shift();
      else event.currentTarget.remove();
    }, src: sources.shift() }));
  return frame;
}

export async function renderTheater(ctx, tab = 'home', discovery = null) {
  const isList = tab === 'list';
  const requests = tab === 'requests';
  if (ctx.acquisition) ctx.labReady = false;
  const filters = ctx.discoverFilters || {};
  let row = ['popular', 'upcoming', 'personal'].includes(filters.row) ? filters.row : 'trending', generation = 0, pollTimer;
  const acquisitionPath = discovery?.acquisitionPath || '/api/video/acquisition';
  let activity = { saved: [], fresh: [], notifications: [] }, activityTimer, inboxCleanup, activityBusy = false;
  let year = '', minScore = '', hideOwned = filters.hideOwned !== false;
  let results = [];
  let alive = true, searchTimer, featuredIndex = 0, data = null;
  let kind = tab === 'movies' ? 'movie' : tab === 'tv' ? 'tv' : 'all', genre = '', query = '';
  if (discovery) {
    kind = requests ? 'all' : filters.kind || 'all';
    query = requests ? '' : filters.query || '';
  }
  // One in-memory return point, cleared with the viewer's other browse state.
  const returning = filters.returnBrowse?.tab === tab ? filters.returnBrowse : null;
  delete filters.returnBrowse;
  delete filters.detailAction;
  delete filters.episodeOrigin;
  const defaultKind = tab === 'movies' ? 'movie' : tab === 'tv' ? 'tv' : 'all';
  if (returning) ({ kind, genre, year, minScore, query, featuredIndex } = returning);
  if (filters.searchQuery) { query = filters.searchQuery; delete filters.searchQuery; }
  const activeHref = tab === 'home' ? '#/watch' : '#/watch/' + tab;
  const saved = new Set(), pending = new Set(), dismissed = new Set(), dismissPending = new Set(), knownItems = new Map();
  let previewCard = null, previewTimer, previewOpener;
  let returnCard = null, lastControl = null, restoring = false;
  const rowFocus = new Map();
  const landscapes = new WeakMap();
  let heroAction = -1;
  const home = tab === 'home' && !discovery;
  function rememberHero(event) {
    const action = event.target.closest('a, button');
    if (!action) return;
    heroAction = [...featureSlot.querySelectorAll('a, button')].indexOf(action);
    returnCard = null;
  }
  function rememberCard(event) {
    const card = event.target.closest?.('.t-card');
    if (!card) return;
    heroAction = -1;
    const track = card.closest('.t-rail');
    const group = track || catalog;
    const slot = [...group.querySelectorAll('.t-card')].indexOf(card);
    const control = event.target.closest('a, button');
    lastControl = control;
    returnCard = { rail: track?.getAttribute('aria-label'), slot,
      id: card.dataset.titleId, series: card.dataset.series,
      action: [...card.querySelectorAll('a, button')].indexOf(control) };
    if (track) { rowFocus.delete(track); rowFocus.set(track, card); }
  }
  const preview = el('aside', { class: 't-info-preview', popover: 'manual', 'aria-label': 'Title preview', hidden: true });
  const saveButtons = new Set();
  const railMeasurements = [];
  let resizeObserver;
  const box = el('div', { class: `theater-page${isList ? ' t-list-page' : ''}` });
  const notice = el('div', { class: 't-notice', role: 'status', 'aria-live': 'polite' });
  const catalog = el('div', { class: 't-catalog', id: 'theater-catalog' });
  catalog.addEventListener('focusin', rememberCard);
  catalog.addEventListener('click', rememberCard, true);
  const featureSlot = el('div', { class: 't-feature-slot' });
  const resultStatus = el('p', { class: 't-results-status', role: 'status' });
  const search = el('input', { type: 'search', placeholder: 'Search movies and shows', 'aria-label': 'Search movies and shows', autocomplete: 'off' });
  search.maxLength = 150;
  if (tab === 'movies' || tab === 'tv' || isList) {
    search.placeholder = isList ? 'Search My List' : tab === 'movies' ? 'Search movies' : 'Search TV shows';
    search.setAttribute('aria-label', search.placeholder);
  }
  const clear = el('button', { type: 'button', class: 't-search-clear', hidden: true, 'aria-label': 'Clear search', onclick: () => {
    search.value = ''; queueSearch(); search.focus();
  } }, icon('close'));
  const typeSelect = el('select', { 'aria-label': 'Filter by title type', onchange: () => { kind = typeSelect.value; runSearch(); } },
    el('option', { value: 'all' }, 'All titles'),
    el('option', { value: 'movie' }, 'Movies'), el('option', { value: 'tv' }, 'TV shows'));
  typeSelect.value = kind;
  if (tab === 'movies' || tab === 'tv') typeSelect.disabled = true;
  const genreSelect = el('select', { 'aria-label': 'Filter by genre', onchange: () => { genre = genreSelect.value; renderCatalog(); } }, el('option', { value: '' }, 'All genres'));
  const sourceSelect = el('select', { 'aria-label': 'Browse by', onchange: () => {
    row = sourceSelect.value;
    search.value = '';
    runSearch();
  } }, ['trending', 'popular', 'upcoming', 'personal'].map(value => el('option', { value }, value[0].toUpperCase() + value.slice(1))));
  sourceSelect.value = row;
  const yearSelect = el('select', { 'aria-label': 'Filter by year', onchange: () => { year = yearSelect.value; renderCatalog(); } },
    el('option', { value: '' }, 'All years'), Array.from({ length: new Date().getFullYear() - 1898 }, (_, i) => new Date().getFullYear() + 2 - i)
      .map(value => el('option', { value }, value)));
  const scoreSelect = el('select', { 'aria-label': 'Minimum score', onchange: () => { minScore = scoreSelect.value; renderCatalog(); } },
    el('option', { value: '' }, 'Any score'), [5, 6, 7, 8, 9].map(value => el('option', { value }, `${value}+ score`)));
  const ownedCheck = el('input', { type: 'checkbox', checked: hideOwned, onchange: () => {
    hideOwned = ownedCheck.checked; filters.hideOwned = hideOwned; renderCatalog();
  } });
  const ownedControl = el('label', { class: 't-hide-owned' }, ownedCheck, 'Hide in library');
  const inbox = el('section', { class: 't-activity-inbox', 'aria-label': 'Theater activity' });

  if (discovery) {
    search.value = query;
    clear.hidden = !query;
    search.placeholder = requests ? 'Search my requests' : 'Search titles';
    search.setAttribute('aria-label', search.placeholder);
  }
  search.value = query;
  clear.hidden = !query;
  yearSelect.value = year;
  scoreSelect.value = minScore;
  const reset = el('button', { type: 'button', class: 't-reset-filters', hidden: true, onclick: () => {
    genre = genreSelect.value = year = yearSelect.value = minScore = scoreSelect.value = search.value = '';
    kind = typeSelect.value = defaultKind;
    search.focus();
    runSearch();
  } }, 'Clear filters');
  const navigation = el('nav', { class: 't-nav', 'aria-label': 'Theater browse' },
    [['#/watch', 'Home'], ['#/watch/movies', 'Movies'], ['#/watch/tv', 'TV shows'], ['#/watch/list', 'My List'],
      ['#/watch/discover', 'Discover'], ['#/watch/requests', 'Requests']].filter(([href]) =>
        ctx.acquisition || !['#/watch/discover', '#/watch/requests'].includes(href)).map(([href, label]) =>
      el('a', { href, 'aria-current': href === activeHref ? 'page' : null }, label)));
  const searchForm = el('form', { class: 't-search', role: 'search', onsubmit: event => { event.preventDefault(); runSearch(); } },
    icon('search'), search, clear);
  const tools = el('div', { class: 't-browse-tools', id: 'theater-tools' }, el('div', { class: 't-tools-label' }, el('span', { class: 't-eyebrow' }, discovery ? (requests ? 'My requests' : 'Discover') : isList ? 'Your collection' : 'Browse your library'),
    el('p', { class: 't-library-count' }, isList ? 'Saved movies and shows' : '')),
  el('div', { class: 't-filter-controls' }, searchForm, typeSelect.disabled ? null : typeSelect, genreSelect, yearSelect, scoreSelect, discovery && !requests ? sourceSelect : null, discovery && !requests ? ownedControl : null, reset));
  const searchToggle = el('button', { type: 'button', class: 't-open-tools', 'aria-controls': 'theater-tools',
    'aria-label': 'Search and filters', onclick: () => setTools(tools.hidden, true) },
    icon('search'), el('span', {}, 'Search & filter'));
  function setTools(open, move = false) {
    tools.hidden = !open;
    searchToggle.setAttribute('aria-expanded', String(open));
    if (move) {
      if (open) {
        tools.scrollIntoView({ block: 'start', behavior: 'instant' });
        search.focus({ preventScroll: true });
      } else searchToggle.focus();
    }
  }
  featureSlot.addEventListener('focusin', rememberHero);
  featureSlot.addEventListener('click', rememberHero, true);
  setTools(!home || !!(returning?.tools || query || genre || year || minScore || kind !== defaultKind));
  box.classList.toggle('t-home', home);
  box.append(el('header', { class: 't-browse-bar' }, navigation, home ? searchToggle : null),
  ...(home ? [tools, featureSlot] : [featureSlot, tools]), notice, ...(requests ? [inbox] : []), resultStatus, catalog, preview,
  el('footer', { class: 't-footer' }, el('span', {}, 'UNISON', el('span', {}, ' THEATER')),
    el('p', {}, 'Your stories. Your place.'), ctx.acquisition
      ? (discovery && !requests
        ? el('a', { href: '#/watch/requests' }, 'My requests ', icon('right'))
        : el('a', { href: '#/watch/discover' }, 'Discover something new ', icon('right')))
      : null));
  ctx.setWatchTab(tab === 'home' ? 'watch' : tab);
  document.body.classList.add('theater-browse');
  ctx.show(box);
  const activeTab = navigation.querySelector('[aria-current="page"]');
  if (filters.focusTab === activeHref) activeTab?.focus({ preventScroll: true });
  delete filters.focusTab;
  navigation.addEventListener('click', event => {
    const link = event.target.closest('a');
    if (link && !event.detail && !event.ctrlKey && !event.metaKey && !event.shiftKey) filters.focusTab = link.getAttribute('href');
  });
  if (activeTab && navigation.scrollWidth > navigation.clientWidth) {
    navigation.scrollLeft = filters.navOffset || 0;
    const a = activeTab.getBoundingClientRect(), n = navigation.getBoundingClientRect();
    if (a.left < n.left || a.right > n.right) navigation.scrollLeft += a.left - n.left - (n.width - a.width) / 2;
  }
  const onResize = () => { closePreview(); railMeasurements.forEach(measure => measure()); };
  const onScroll = event => { if (!preview.contains(event.target)) closePreview(); };
  window.addEventListener('scroll', onScroll, { passive: true, capture: true });
  window.addEventListener('resize', onResize, { passive: true });
  function cleanup() {
    alive = false;
    filters.navOffset = navigation.scrollLeft;
    if (/^#\/watch\/(item|play)\//.test(location.hash)) {
      filters.returnBrowse = { tab, kind, genre, year, minScore, query, featuredIndex, y: window.scrollY, returnCard, heroAction, tools: !tools.hidden,
        rows: new Map([...rowFocus].map(([track, card]) => [track.getAttribute('aria-label'), {
          id: card.dataset.titleId, series: card.dataset.series, slot: [...track.querySelectorAll('.t-card')].indexOf(card)
        }])),
        offsets: new Map([...catalog.querySelectorAll('.t-rail')].map(t => [t.getAttribute('aria-label'), t.scrollLeft])) };
    }
    generation++;
    clearTimeout(pollTimer);
    clearTimeout(activityTimer);
    inboxCleanup?.();
    clearTimeout(searchTimer);
    closePreview();
    resizeObserver?.disconnect();
    window.removeEventListener('resize', onResize);
    window.removeEventListener('scroll', onScroll, true);
    document.body.classList.remove('theater-browse');
  }
  ctx.onLeave(cleanup);
  search.addEventListener('input', queueSearch);
  search.addEventListener('keydown', event => {
    if (event.key === 'Escape' && search.value) { event.preventDefault(); search.value = ''; queueSearch(); }
  });
  catalog.append(el('div', { class: 't-loading', role: 'status' }, el('span', { class: 't-loading-dot', 'aria-hidden': 'true' }), 'Opening your Theater…'));
  try {
    data = await ctx.api('/api/video/browse').catch(error => {
      if (!discovery) throw error;
      return {};
    });
    if (!alive) return;
    data = data || {};
    if (!isList && !discovery) box.querySelector('.t-library-count').textContent =
      (data.titles || []).filter(i => i.kind === 'movie').length + ' movies · ' +
      (data.titles || []).filter(i => i.kind === 'show').length + ' shows';
    for (const item of data.titles || []) knownItems.set(item.id, item);
    for (const item of [...(data.featured || []), ...(data.myList || []), ...(data.continueWatching || []), ...(data.nextUp || []), ...(data.rails || []).flatMap(rail => rail.items || [])]) {
      if (item?.id) knownItems.set(item.id, item);
    }
    for (const item of data.myList || []) if (listId(item)) saved.add(listId(item));
    for (const id of data.dismissed || []) dismissed.add(id);
    if (!filters.row && ['popular', 'upcoming', 'personal'].includes(data.profile?.discoverDefault)) {
      row = sourceSelect.value = data.profile.discoverDefault;
    }
    updateGenres();
    if (ctx.acquisition) await refreshActivity();
    if (!alive) return;
    if (discovery || (query && ctx.acquisition && !isList)) {
      if (!discovery && tab === 'home') renderFeature();
      await loadDiscovery();
      if (alive) restoreBrowse();
      return;
    }
    if (isList) renderListHeading();
    else if (tab === 'home') renderFeature();
    renderCatalog();
    restoreBrowse();
  } catch {
    if (!alive) return;
    catalog.replaceChildren(emptyState('The curtain is taking a moment.', 'We couldn’t load your Theater. Please try again.',
      el('button', { class: 't-button t-button-primary', onclick: () => { cleanup(); renderTheater(ctx, tab, discovery); } }, 'Try again')));
  }

  function resolveCard(group, origin) {
    const cards = [...(group?.querySelectorAll('.t-card') || [])];
    return cards.find(c => c.dataset.titleId === origin.id)
      || (origin.series && cards.find(c => c.dataset.series === origin.series))
      || cards[Math.min(origin.slot, cards.length - 1)];
  }
  function restoreBrowse() {
    if (!returning) return;
    requestAnimationFrame(() => {
      if (!alive || box.contains(document.activeElement)) return;
      for (const track of catalog.querySelectorAll('.t-rail')) {
        const key = track.getAttribute('aria-label');
        const saved = returning.rows?.get(key);
        const card = saved && resolveCard(track, saved);
        if (card) rowFocus.set(track, card);
        const left = returning.offsets.get(key);
        if (left) track.scrollTo({ left, behavior: 'instant' });
      }
      window.scrollTo(0, returning.y);
      const origin = returning.returnCard;
      if (!origin) {
        if (returning.heroAction >= 0) {
          const button = featureSlot.querySelectorAll('a, button')[returning.heroAction];
          (button || activeTab)?.focus({ preventScroll: true });
        }
        return;
      }
      const group = origin.rail ? [...catalog.querySelectorAll('.t-rail')]
        .find(track => track.getAttribute('aria-label') === origin.rail) : catalog;
      const card = resolveCard(group, origin);
      const target = card?.querySelectorAll('a, button')[origin.action] || card?.querySelector('a, button') || activeTab;
      restoring = true;
      lastControl = target;
      if (card) alignSelection(card);
      target?.focus({ preventScroll: true });
      target?.scrollIntoView({ block: 'nearest', inline: 'nearest', behavior: 'instant' });
      restoring = false;
    });
  }

  function listItems() {
    const map = new Map();
    for (const item of [...(data?.myList || []), ...knownItems.values()]) {
      const id = listId(item);
      if (saved.has(id) && (!map.has(id) || item.kind === 'show')) map.set(id, item);
    }
    for (const source of activity.saved || []) {
      if (source.playId) continue;
      const item = fromSource(source);
      if (!source.playId || !map.has(source.playId)) map.set(item.id, item);
    }
    return [...map.values()];
  }

  function updateSaved() {
    for (const entry of [...saveButtons]) {
      if (!box.contains(entry.button)) { saveButtons.delete(entry); continue; }
      const active = saved.has(entry.id);
      entry.button.replaceChildren(icon(active ? 'check' : 'plus'));
      if (!entry.compact) entry.button.append(document.createTextNode(active ? 'In My List' : 'My List'));
      entry.button.setAttribute('aria-pressed', String(active));
      entry.button.setAttribute('aria-label', `${active ? 'Remove' : 'Add'} ${entry.title} ${active ? 'from' : 'to'} My List`);
      entry.button.title = `${active ? 'Remove from' : 'Add to'} My List`;
      entry.button.disabled = pending.has(entry.id);
    }
  }

  function saveButton(item, compact = false) {
    const id = listId(item);
    if (!id) return null;
    const button = el('button', { type: 'button', class: compact ? 't-icon-button t-save' : 't-button t-button-glass', onclick: async () => {
      if (pending.has(id)) return;
      const next = !saved.has(id);
      pending.add(id); updateSaved(); notice.textContent = '';
      try {
        const result = await ctx.api(`/api/video/my-list/${encodeURIComponent(id)}`, { method: 'PUT', body: { saved: next } });
        if (!alive) return;
        if (result.saved) saved.add(id); else saved.delete(id);
        notice.textContent = `${titleOf(item)} ${result.saved ? 'added to' : 'removed from'} My List.`;
        // Keep focus stable on the control that changed a list or rail.
        const focusOnSave = document.activeElement === button;
        if (isList || !query) renderCatalog();
        if (focusOnSave && !button.isConnected) {
          const replacement = [...saveButtons].find(entry => entry.id === id && entry.button.isConnected);
          if (replacement) replacement.button.focus({ preventScroll: true });
          else search.focus({ preventScroll: true });
        }
      } catch {
        if (alive) notice.textContent = 'Couldn’t update My List. Please try again.';
      } finally {
        pending.delete(id);
        if (alive) updateSaved();
      }
    } });
    saveButtons.add({ button, id, title: titleOf(item), compact });
    return button;
  }

  function dismissButton(item) {
    const id = listId(item);
    if (!id) return null;
    const label = dismissed.has(id) ? 'Restore to suggestions' : 'Hide from suggestions';
    return el('button', { type: 'button', class: 't-dismiss', disabled: dismissPending.has(id),
      'aria-label': label + ' · ' + titleOf(item), onclick: () => setDismissed(item, !dismissed.has(id)) }, label);
  }

  async function setDismissed(item, value) {
    const id = listId(item);
    if (dismissPending.has(id)) return;
    dismissPending.add(id);
    const focused = document.activeElement;
    const oldCard = focused?.closest('.t-card') || previewCard;
    const fallbackId = oldCard?.nextElementSibling?.dataset.titleId || oldCard?.previousElementSibling?.dataset.titleId;
    try {
      const result = await ctx.api(`/api/video/dismissed/${encodeURIComponent(id)}`, { method: 'PUT', body: { dismissed: value } });
      if (!alive) return;
      const active = typeof result?.dismissed === 'boolean' ? result.dismissed : value;
      if (active) dismissed.add(id); else dismissed.delete(id);
      closePreview();
      renderCatalog();
      if (tab === 'home') renderFeature();
      notice.replaceChildren(document.createTextNode(`${titleOf(item)} ${active ? 'hidden from suggestions.' : 'restored to suggestions.'}`));
      if (active) notice.append(el('button', { type: 'button', class: 't-undo', onclick: () => setDismissed(item, false) }, 'Undo'));
      if (focused && !focused.isConnected) {
        const next = [...catalog.querySelectorAll('.t-card')].find(node => node.dataset.titleId === fallbackId);
        (next?.querySelector('a') || notice.querySelector('button') || search).focus({ preventScroll: true });
      }
    } catch { if (alive) notice.textContent = 'Couldn’t update your preferences. Please try again.'; }
    finally { dismissPending.delete(id); }
  }

  function closePreview() {
    clearTimeout(previewTimer);
    previewCard?.classList.remove('t-preview-active');
    previewCard = null;
    if (preview.hidePopover && preview.matches(':popover-open')) preview.hidePopover();
    preview.hidden = true;
  }

  function protectEpisode(item) {
    return item.kind === 'episode' && data.profile?.spoilerBlur && !item.watched && !item.positionMs && !progressOf(item);
  }
  function episodePicture(item, wide) {
    const frame = picture(item, wide);
    if (protectEpisode(item)) frame.classList.add('t-spoiler');
    return frame;
  }
  function schedulePreview(node, item, focus = false) {
    clearTimeout(previewTimer);
    if (restoring || (!focus && node.classList.contains('t-card-wide'))) return;
    if (focus && previewCard === node) { preview.querySelector('a, button')?.focus(); return; }
    if (matchMedia('(hover: none), (max-width: 640px)').matches || previewCard === node) return;
    previewTimer = setTimeout(() => {
      if (!alive || !node.isConnected) return;
      closePreview();
      previewCard = node;
      previewOpener = node.contains(document.activeElement) ? document.activeElement : node.querySelector('a, button');
      node.classList.add('t-preview-active');
      const action = primaryAction(item);
      const external = item.sourceCard && !item.sourceCard.playId;
      preview.replaceChildren(episodePicture(item, true), el('div', { class: 't-preview-copy' },
        el('h3', {}, titleOf(item)),
        item.kind === 'episode' ? el('p', { class: 't-card-caption' }, item.title) : null,
        el('p', { class: 't-preview-meta' }, meta(item).join(' · ')),
        el('p', { class: 't-preview-summary' }, protectEpisode(item)
          ? 'Episode summary hidden by your spoiler settings.' : item.summary || item.overview || 'Explore this title in your Theater.'),
        external ? el('div', { class: 't-preview-actions' }, discoveryAction(item.sourceCard)) : el('div', { class: 't-preview-actions' },
          el('a', { class: 't-button t-button-primary', href: action.href }, icon('play'), action.label),
          saveButton(item, true), el('a', { class: 't-icon-button', href: detailHref(item), 'aria-label': `Details for ${titleOf(item)}` }, icon('info'))),
        external ? null : dismissButton(item)));
      preview.hidden = false;
      const rect = node.getBoundingClientRect(), width = Math.min(360, innerWidth - 32);
      preview.style.width = `${width}px`;
      preview.style.left = `${Math.max(16, Math.min(innerWidth - width - 16, rect.left - (width - rect.width) / 2))}px`;
      if (preview.showPopover) preview.showPopover();
      else preview.removeAttribute('popover');
      preview.style.top = `${Math.max(12, Math.min(innerHeight - preview.offsetHeight - 12, rect.top - 22))}px`;
      updateSaved();
      if (focus) preview.querySelector('a, button')?.focus();
    }, focus ? 0 : 320);
  }
  preview.addEventListener('click', () => {
    if (previewOpener) rememberCard({ target: previewOpener });
  }, true);
  preview.addEventListener('pointerenter', () => clearTimeout(previewTimer));
  preview.addEventListener('pointerleave', () => { if (!preview.contains(document.activeElement)) closePreview(); });
  preview.addEventListener('focusout', () => { previewTimer = setTimeout(() => { if (!preview.contains(document.activeElement)) closePreview(); }, 180); });
  box.addEventListener('keydown', event => {
    if (event.defaultPrevented || event.metaKey || event.ctrlKey || event.altKey) return;
    if (event.key === '/' && !event.target.closest('select, input, textarea')) {
      event.preventDefault();
      setTools(true, true);
      return;
    }
    if (home && event.key === 'Escape' && tools.contains(event.target) && !event.target.closest('select')) {
      event.preventDefault();
      setTools(false, true);
      return;
    }
    if (event.key === 'Escape' && featureSlot.contains(event.target)) {
      event.preventDefault();
      activeTab?.focus();
      return;
    }
    if (home && event.target === searchToggle && event.key === 'ArrowLeft') {
      event.preventDefault();
      [...navigation.querySelectorAll('a')].at(-1)?.focus();
      return;
    }
    if (event.key === 'Escape' && previewCard) {
      const anchor = previewOpener;
      closePreview();
      anchor?.focus({ preventScroll: true });
      clearTimeout(previewTimer);
      event.preventDefault();
      return;
    }
    if (preview.contains(event.target) && ['ArrowLeft', 'ArrowRight', 'ArrowUp', 'ArrowDown'].includes(event.key)) {
      const controls = [...preview.querySelectorAll('a, button:not(:disabled)')];
      const index = controls.indexOf(event.target);
      controls[(index + (['ArrowRight', 'ArrowDown'].includes(event.key) ? 1 : controls.length - 1)) % controls.length]?.focus();
      event.preventDefault(); return;
    }
    if (event.key === 'Escape' && catalog.contains(event.target) && activeTab) {
      event.preventDefault();
      activeTab.focus();
      return;
    }
    if (navigation.contains(event.target) && ['ArrowLeft', 'ArrowRight', 'Home', 'End', 'Escape'].includes(event.key)) {
      const links = [...navigation.querySelectorAll('a')];
      const i = links.indexOf(event.target);
      const target = event.key === 'Home' ? links[0] : event.key === 'End' ? links.at(-1) :
        event.key === 'Escape' ? activeTab : links[i + (event.key === 'ArrowRight' ? 1 : -1)];
      event.preventDefault();
      (target || (home && event.key === 'ArrowRight' ? searchToggle : null))?.focus();
      return;
    }
    if (event.key === 'ArrowDown' && (navigation.contains(event.target) || featureSlot.contains(event.target))) {
      if (navigation.contains(event.target) && lastControl && catalog.contains(lastControl)) {
        event.preventDefault();
        lastControl.focus();
        return;
      }
      if (navigation.contains(event.target) && !featureSlot.hidden && featureSlot.querySelector('.t-button-primary')) {
        event.preventDefault(); featureSlot.querySelector('.t-button-primary').focus(); return;
      }
      const track = [...rowFocus.keys()].reverse().find(t => t.isConnected && t.contains(rowFocus.get(t)));
      const first = rowFocus.get(track) || catalog.querySelector('.t-card');
      if (first) { event.preventDefault(); first.querySelector('a, button')?.focus(); }
      return;
    }
    if (!['ArrowLeft', 'ArrowRight', 'ArrowUp', 'ArrowDown', 'Home', 'End'].includes(event.key) || event.target.closest('input, select')) return;
    const current = event.target.closest('.t-card');
    if (!current) return;
    let target;
    if (event.key === 'Home' || event.key === 'End') {
      const siblings = [...current.parentElement.querySelectorAll('.t-card')];
      target = event.key === 'Home' ? siblings[0] : siblings.at(-1);
    } else if (current.closest('.t-rail') && ['ArrowUp', 'ArrowDown'].includes(event.key)) {
      const tracks = [...catalog.querySelectorAll('.t-rail')];
      const adjacent = tracks[tracks.indexOf(current.closest('.t-rail')) + (event.key === 'ArrowDown' ? 1 : -1)];
      target = rowFocus.get(adjacent) || adjacent?.querySelector('.t-card');
      if (!target && event.key === 'ArrowUp') {
        event.preventDefault();
        closePreview();
        (featureSlot.querySelector('a, button') || activeTab)?.focus();
        return;
      }
    } else if (event.key === 'ArrowLeft' || event.key === 'ArrowRight') {
      const sibling = event.key === 'ArrowLeft' ? current.previousElementSibling : current.nextElementSibling;
      if (sibling?.classList.contains('t-card')) target = sibling;
    } else {
      const down = event.key === 'ArrowDown';
      const cards = [...catalog.querySelectorAll('.t-card')];
      const rect = current.getBoundingClientRect(), x = rect.left + rect.width / 2, y = rect.top + rect.height / 2;
      target = cards.filter(node => node !== current).map(node => {
        const r = node.getBoundingClientRect(), dy = r.top + r.height / 2 - y, dx = Math.abs(r.left + r.width / 2 - x);
        return { node, dy, score: Math.abs(dy) + dx * 2 };
      }).filter(entry => down ? entry.dy > rect.height / 2 : entry.dy < -rect.height / 2).sort((a, b) => a.score - b.score)[0]?.node;
    }
    if (target) {
      event.preventDefault(); event.stopPropagation(); closePreview();
      alignSelection(target);
      target.querySelector('a, button')?.focus({ preventScroll: true });
      target.scrollIntoView({ block: 'nearest', inline: 'nearest', behavior: matchMedia('(prefers-reduced-motion: reduce)').matches ? 'auto' : 'smooth' });
    }
  });

  function renderListHeading() {
    featureSlot.append(el('section', { class: 't-list-heading' }, el('span', { class: 't-eyebrow' }, data.profileName),
      el('h1', {}, 'My List')));
  }

  function renderFeature() {
    featureSlot.replaceChildren();
    const featured = (data.featured || []).filter(item => item?.id && !dismissed.has(listId(item))).slice(0, 8);
    if (!featured.length) {
      featureSlot.append(el('section', { class: 't-welcome' }, el('span', { class: 't-eyebrow' }, 'Welcome to Unison Theater'),
        el('h1', {}, 'Make room for a great story.'), el('p', {}, ctx.acquisition ? 'Explore your collection, pick up where you left off, or find something new.' : 'Explore your collection and pick up where you left off.'),
        ctx.acquisition ? el('a', { class: 't-button t-button-primary', href: '#/watch/discover' }, 'Discover titles', icon('right')) : null));
      return;
    }
    const art = el('div', { class: 't-hero-art', 'aria-hidden': 'true' });
    const copy = el('div', { class: 't-hero-copy', 'aria-live': 'polite', 'aria-atomic': 'true' });
    const counter = el('span', { class: 't-slide-count', 'aria-live': 'off' });
    const dots = el('div', { class: 't-slide-dots', role: 'group', 'aria-label': 'Choose featured title' });
    const hero = el('section', { class: 't-hero', role: 'region', 'aria-roledescription': 'carousel', 'aria-label': 'Featured in your Theater', tabindex: '0' }, art, copy);
    function change(index) {
      featuredIndex = (index + featured.length) % featured.length;
      const item = featured[featuredIndex], action = primaryAction(item);
      const image = picture(item, true, true);
      if (protectEpisode(item)) image.classList.add('t-spoiler');
      art.replaceChildren(image);
      hero.classList.toggle('t-hero-no-backdrop', !artwork(item.backdrop || item.still));
      copy.replaceChildren(...[el('div', { class: 't-feature-label' }, el('span', { class: 't-feature-spark', 'aria-hidden': 'true' }, '✦'), ' In the spotlight'),
        el('h1', {}, titleOf(item)),
        item.kind === 'episode' ? el('p', { class: 't-hero-episode' }, item.title) : null,
        el('div', { class: 't-meta' }, meta(item).map(value => el('span', {}, value))),
        el('p', { class: 't-hero-summary' }, protectEpisode(item) ? 'Episode summary hidden' : item.summary || item.overview || ''),
        item.genres?.length ? el('p', { class: 't-hero-genres' }, item.genres.slice(0, 3).join(' · ')) : null,
        el('div', { class: 't-hero-actions' }, el('a', { class: 't-button t-button-primary', href: action.href, 'aria-label': `${action.label} ${titleOf(item)}` }, icon(action.icon), action.label),
          el('a', { class: 't-button t-button-glass', href: detailHref(item) }, icon('info'), 'More info'), saveButton(item)),
        !item.watched && progressOf(item) > 0 ? el('div', { class: 't-hero-progress' }, progressBar(item), el('span', {}, `${Math.round(progressOf(item))}% watched`)) : null].filter(Boolean));
      counter.textContent = `${String(featuredIndex + 1).padStart(2, '0')} / ${String(featured.length).padStart(2, '0')}`;
      [...dots.children].forEach((button, index) => button.setAttribute('aria-pressed', String(index === featuredIndex)));
      updateSaved();
    }
    for (let index = 0; index < featured.length; index++) dots.append(el('button', { type: 'button', class: 't-slide-dot',
      'aria-label': `Show ${titleOf(featured[index])}`, onclick: () => change(index) }, el('span', { 'aria-hidden': 'true' })));
    if (featured.length > 1) hero.append(el('div', { class: 't-hero-controls' }, dots, counter,
      el('button', { type: 'button', class: 't-icon-button', 'aria-label': 'Previous featured title', onclick: () => change(featuredIndex - 1) }, icon('left')),
      el('button', { type: 'button', class: 't-icon-button', 'aria-label': 'Next featured title', onclick: () => change(featuredIndex + 1) }, icon('right'))));
    hero.addEventListener('keydown', event => {
      if (event.key === 'ArrowUp') {
        event.preventDefault(); activeTab?.focus(); return;
      }
      const group = event.target.closest('.t-hero-actions');
      if (group && ['ArrowLeft', 'ArrowRight'].includes(event.key)) {
        const actions = [...group.querySelectorAll('a, button')];
        const target = actions[actions.indexOf(event.target) + (event.key === 'ArrowRight' ? 1 : -1)];
        event.preventDefault();
        if (target) target.focus();
        else if (featured.length > 1) {
          change(featuredIndex + (event.key === 'ArrowRight' ? 1 : -1));
          copy.querySelector('.t-button-primary')?.focus();
        }
        return;
      }
      if (event.target.closest('.t-hero-copy')) return;
      if (featured.length < 2 || !['ArrowLeft', 'ArrowRight', 'Home', 'End'].includes(event.key)) return;
      event.preventDefault();
      change(event.key === 'Home' ? 0 : event.key === 'End' ? featured.length - 1 : featuredIndex + (event.key === 'ArrowRight' ? 1 : -1));
    });
    featureSlot.append(hero);
    change(Math.min(featuredIndex, featured.length - 1));
  }

  function progressBar(item) {
    const value = progressOf(item);
    return el('div', { class: 't-progress', role: 'progressbar', 'aria-label': `${titleOf(item)} watch progress`, 'aria-valuemin': 0, 'aria-valuemax': 100, 'aria-valuenow': Math.round(value) },
      el('span', { style: `width:${value}%` }));
  }

  function alignSelection(card) {
    const track = card.closest('.t-rail');
    if (!home || !track || !matchMedia('(min-width: 880px)').matches) return;
    const old = track.querySelector('.t-selected');
    if (old === card) return;
    old?.classList.remove('t-selected');
    track.classList.add('t-anchored');
    card.classList.add('t-selected');
    const create = landscapes.get(card);
    if (create) {
      card.querySelector('.t-card-art-link').append(create());
      landscapes.delete(card);
    }
    const inset = parseFloat(getComputedStyle(track).paddingLeft) || 0;
    track.scrollTo({ left: track.scrollLeft + card.getBoundingClientRect().left -
      track.getBoundingClientRect().left - inset, behavior: 'instant' });
  }

  function card(item, wide = false) {
    const action = primaryAction(item), p = progressOf(item);
    if (wide && item.kind === 'episode' && !item.positionMs && !p) action.label = 'Play next episode';
    const frame = episodePicture(item, wide);
    const source = item.sourceCard;
    const external = source && !source.playId;
    const details = (attrs, child) => external
      ? el('button', { ...attrs, type: 'button', 'aria-haspopup': 'dialog', onclick: () => showDiscovery(source) }, child)
      : el('a', { ...attrs, href: detailHref(item) }, child);
    const mainLink = wide && !external && action.href.startsWith('#/watch/play/')
      ? el('a', { class: 't-card-art-link', href: action.href, 'aria-label': `${action.label} ${titleOf(item)}` }, frame)
      : details({ class: 't-card-art-link', 'aria-label': `Details for ${titleOf(item)}` }, frame);
    if (item.badge) mainLink.append(el('span', { class: 't-card-badge' }, item.badge));
    if (item.watched) mainLink.append(el('span', { class: 't-watched', 'aria-label': 'Watched' }, icon('check')));
    const actions = external ? el('div', { class: 't-card-actions' },
      el('button', { type: 'button', class: 't-icon-button', 'aria-label': `More information about ${titleOf(item)}`, onclick: () => showDiscovery(source) }, icon('info'))) : el('div', { class: 't-card-actions' },
      el('a', { class: 't-icon-button t-card-play', href: action.href, 'aria-label': `${action.label} ${titleOf(item)}`, title: action.label }, icon('play')),
      saveButton(item, true), el('a', { class: 't-icon-button', href: detailHref(item), 'aria-label': `More information about ${titleOf(item)}`, title: 'More info' }, icon('info')));
    const node = el('article', { class: `t-card${wide ? ' t-card-wide' : ''}`, 'data-title-id': source?.requestId || item.id, 'data-series': item.showId },
      el('div', { class: 't-card-visual' }, mainLink, actions, p > 0 && !item.watched ? progressBar(item) : null),
      details({ class: 't-card-title' }, titleOf(item)),
      requests && source?.kind === 'show' && source.requestId ? el('p', { class: 't-card-caption' },
        source.seasons?.length ? (source.seasons.length === 1 ? 'Season ' : 'Seasons ') + source.seasons.join(', ') : 'Whole series') : null,
      item.kind === 'episode' ? el('p', { class: 't-card-caption' }, protectEpisode(item)
        ? (item.seasonNum != null ? `S${item.seasonNum} E${item.episodeNum}` : 'Episode') : item.subtitle || item.title) : null,
      el('p', { class: 't-card-meta' }, wide && p > 0 && item.durationMs > item.positionMs && !item.watched
        ? `${duration(item.durationMs - (item.positionMs || 0))} left` : meta(item).slice(0, 3).join(' · ')),
      !external && (wide || item.resumeId) ? el('a', { class: 't-resume-link', href: action.href }, icon('play'), action.label) : null,
      source ? (external ? discoveryAction(source) : el('span', { class: 't-owned' }, icon('check'), 'In library')) : null);
    if (!wide && home) landscapes.set(node, () => episodePicture(item, true));
    node.addEventListener('pointerenter', event => { if (event.pointerType === 'mouse') schedulePreview(node, item); });
    node.addEventListener('pointerleave', () => { clearTimeout(previewTimer); previewTimer = setTimeout(() => { if (!preview.matches(':hover') && !preview.contains(document.activeElement)) closePreview(); }, 180); });
    node.addEventListener('focusin', event => {
      if (home && node.closest('.t-rail') && event.target.matches(':focus-visible') &&
          matchMedia('(min-width: 880px)').matches) {
        closePreview();
        alignSelection(node);
      } else schedulePreview(node, item);
    });
    node.setAttribute('aria-keyshortcuts', 'i');
    node.addEventListener('keydown', event => {
      if (event.key === 'i' || event.key === 'Info') { event.preventDefault(); schedulePreview(node, item, true); }
    });
    node.addEventListener('focusout', () => { previewTimer = setTimeout(() => { if (!node.contains(document.activeElement) && !preview.contains(document.activeElement)) closePreview(); }, 180); });
    return node;
  }

  function rail(title, subtitle, items, wide = false, index = 0) {
    if (!items.length) return null;
    const id = `theater-rail-${index}`;
    const track = el('div', { class: `t-rail${wide ? ' t-rail-wide' : ''}`, id, tabindex: '0', 'aria-label': title }, items.map(item => card(item, wide)));
    const before = el('button', { type: 'button', class: 't-icon-button', 'aria-label': `Previous titles in ${title}`, 'aria-controls': id, onclick: () => move(-1) }, icon('left'));
    const after = el('button', { type: 'button', class: 't-icon-button', 'aria-label': `More titles in ${title}`, 'aria-controls': id, onclick: () => move(1) }, icon('right'));
    const section = el('section', { class: 't-rail-section', 'aria-label': title },
      el('div', { class: 't-section-head' }, el('div', {}, el('h2', {}, title), subtitle ? el('p', {}, subtitle) : null),
        el('div', { class: 't-rail-controls' }, before, after)), track);
    function measure() {
      before.disabled = track.scrollLeft <= 2;
      after.disabled = track.scrollLeft + track.clientWidth >= track.scrollWidth - 2;
    }
    function move(direction) {
      track.scrollBy({ left: direction * Math.max(track.clientWidth * .85, 200), behavior: matchMedia('(prefers-reduced-motion: reduce)').matches ? 'auto' : 'smooth' });
    }
    track.addEventListener('scroll', measure, { passive: true });
    track.addEventListener('keydown', event => {
      // Links and save controls keep native keyboard behavior; the rail itself is arrow-scrollable.
      if (event.target !== track) return;
      if (event.key === 'ArrowRight' || event.key === 'ArrowLeft') { event.preventDefault(); move(event.key === 'ArrowRight' ? 1 : -1); }
      else if (event.key === 'Home' || event.key === 'End') { event.preventDefault(); track.scrollTo({ left: event.key === 'Home' ? 0 : track.scrollWidth, behavior: 'auto' }); }
    });
    railMeasurements.push(measure);
    resizeObserver?.observe(track);
    return section;
  }

  function filtered(items) {
    return (items || []).filter(item => item?.id && (kind === 'all' || (kind === 'tv' ? isTv(item) : item.kind === 'movie'))
      && (!genre || (item.genres || []).includes(genre))
      && (!year || Number(item.year) === Number(year))
      && (!minScore || Number(item.score || String(item.rating || '').match(/([0-9.]+)\/10/)?.[1] || 0) >= Number(minScore)));
  }

  function renderCatalog() {
    if (!data || !alive) return;
    closePreview();
    const filtering = !!(query || genre || year || minScore || kind !== defaultKind);
    reset.hidden = !filtering;
    searchToggle.classList.toggle('t-filtered', filtering);
    if (discovery) return renderDiscovery();
    featureSlot.hidden = tab === 'home' && filtering;
    resizeObserver?.disconnect();
    railMeasurements.length = 0;
    rowFocus.clear();
    if (typeof ResizeObserver !== 'undefined') resizeObserver = new ResizeObserver(onResize);
    catalog.replaceChildren();
    resultStatus.textContent = '';
    let sectionIndex = 0;
    function addRail(title, subtitle, items, wide = false) {
      const section = rail(title, subtitle, filtered(items), wide, sectionIndex++);
      if (section) catalog.append(section);
    }
    genreSelect.disabled = false;
    if (query || kind !== 'all' || genre || year || minScore || tab !== 'home') {
      let items = isList ? listItems() : query && ctx.acquisition ? mergedResults() : data.titles || [];
      if (query && (!ctx.acquisition || isList)) {
        const normalize = text => text.toLowerCase().normalize('NFD').replace(/\p{M}/gu, '');
        const needle = normalize(query);
        items = items.filter(item => normalize(titleOf(item)).includes(needle));
      }
      items = filtered(items);
      resultStatus.textContent = `${items.length} ${items.length === 1 ? 'title' : 'titles'}${query ? ` for “${query}”` : genre ? ` in ${genre}` : isList ? ' saved for later' : ''}`;
      if (items.length) {
        const alphabetical = !query && (tab === 'movies' || tab === 'tv');
        if (alphabetical) items.sort((a, b) => titleOf(a).localeCompare(titleOf(b)));
        const grid = el('section', { class: 't-results-grid', 'aria-label': query ? 'Search results' : isList ? 'My List' : 'Filtered titles' }, items.map(item => card(item)));
        const picker = alphabetical && ctx.letterPicker?.(grid, items.map(titleOf));
        if (picker) catalog.append(picker);
        catalog.append(grid);
      }
      else if (filtering) catalog.append(emptyState('No matching titles', 'Try another search or clear your filters.',
        el('button', { type: 'button', class: 't-button t-button-primary', onclick: () => reset.click() }, 'Show all titles')));
      else catalog.append(emptyState(isList && !query && !genre && kind === 'all' ? 'Your next favorites belong here.' : 'No titles found.',
        isList && !query ? 'Use the + button on any movie or show to save it for another evening.' : (ctx.acquisition ? 'Try another title, a different genre, or discover something new.' : 'Try another title or a different genre.'),
        isList && !query
          ? el('a', { class: 't-button t-button-primary', href: '#/watch' }, 'Explore Theater', icon('right'))
          : (ctx.acquisition ? el('a', { class: 't-button t-button-primary', href: '#/watch/discover' }, 'Discover titles', icon('right')) : null)));
    } else {
      const defaults = ['continue', 'next', 'fresh', 'list', 'picks', 'recent', 'series', 'collections', 'genres'];
      const preferences = data.profile?.homeRows;
      const rows = preferences?.length ? [...new Set([...preferences, 'fresh'])] : defaults;
      const queue = new Map();
      for (const item of [...(data.continueWatching || []), ...(data.nextUp || [])]) {
        if (!queue.has(listId(item))) queue.set(listId(item), item);
      }
      for (const key of rows) {
        if (key === 'continue') addRail('Continue watching', '', preferences?.length ? data.continueWatching : [...queue.values()], true);
        else if (key === 'next') { if (preferences?.length) addRail('Up next', '', data.nextUp, true); }
        else if (key === 'list') addRail('My List', '', listItems());
        else if (key === 'fresh') addRail('New for You', 'A new arrival for your next evening.', (activity.fresh || []).map(fromSource));
        else for (const row of data.rails || []) {
          const id = row.id || '';
          const group = id === 'picks' || id === 'rediscover' || id.startsWith('because-') ? 'picks'
            : id.startsWith('collection-') ? 'collections'
            : id === 'uhd' || id.startsWith('genre-') ? 'genres' : id;
          if (group === key) addRail(row.title || 'Explore your collection', '', row.items.filter(item => !dismissed.has(listId(item))));
        }
      }
      if (!catalog.children.length && knownItems.size && !preferences?.length) addRail('Your collection', 'Find something that stays with you.', [...knownItems.values()]);
      if (!catalog.children.length) catalog.append(emptyState('Your Theater is ready for its first story.',
        ctx.acquisition ? 'Discover movies and shows, or keep track of the titles you’ve requested.' : 'Add movies or shows to your video library and scan to see them here.',
        ...(ctx.acquisition ? [
          el('a', { class: 't-button t-button-primary', href: '#/watch/discover' }, 'Discover titles', icon('right')),
          el('a', { class: 't-button t-button-glass', href: '#/watch/requests' }, 'View requests'),
        ] : [])));
    }
    updateSaved();
    requestAnimationFrame(() => { if (alive) onResize(); });
  }

  // Canonical play IDs always resolve through the same local card and playback UI.
  function fromSource(source) {
    const local = source.playId && knownItems.get(source.playId);
    return { ...source, id: source.playId || `remote-${source.kind}-${source.tmdb}`,
      summary: source.overview, contentRating: source.rating, rating: undefined,
      ...local, sourceCard: source };
  }

  function sourceKey(source) { return source.requestId || `${source.kind}:${source.tmdb}:${(source.seasons || []).join(',')}`; }
  function sameTitle(a, b) { return a.kind === b.kind && a.tmdb === b.tmdb; }
  function inProgress(source) {
    return ['queued', 'external_pending', 'series_active', 'monitoring', 'review', 'approved', 'searching', 'requested', 'downloading', 'importing', 'processing', 'pending'].includes(source.status)
      || (!source.playId && ['ready', 'available'].includes(source.status))
      || !!discovery?.inProgress?.(source);
  }
  function labelFor(source) {
    if (source.status === 'external_pending') return 'Awaiting Seerr approval';
    if (source.status === 'monitoring') return 'Approved · Waiting for a release';
    if (source.status === 'series_active') return 'Series download active';
    if (source.status === 'review') return 'Needs review';
    if (source.status === 'downloading' && source.progress >= 0) return 'Downloading · ' + Math.round(source.progress) + '%';
    if (!source.playId && ['ready', 'available'].includes(source.status)) return 'Awaiting library scan';
    if (['approved', 'searching', 'downloading', 'processing'].includes(source.status))
      return { approved: 'Approved', searching: 'Searching', downloading: 'Downloading', processing: 'Processing' }[source.status];
    return discovery?.requestLabel?.(source) || ({ missing: 'Request', available: 'In library', ready: 'Ready' }[source.status]) || source.status || 'Details';
  }

  function discoveryAction(source) {
    const allowed = ctx.labReady !== false && ctx.permissions?.[source.kind === 'movie' ? 'movies' : 'shows'] !== false && (!ctx.lab || source.kind === 'movie' && String(source.tmdb) === '775');
    const explicit = source.status === 'missing' && !source.playId && allowed && !ctx.lab;
    return el('button', { class: 't-acquisition-action', type: 'button',
      'aria-label': `${explicit ? 'Request' : 'Details for'} ${source.title}`,
      onclick: async event => {
        if (!explicit || ctx.lab || ctx.labReady === false) return showDiscovery(source);
        const button = event?.currentTarget;
        if (button) button.disabled = true;
        try {
          await quickRequest(ctx, source, onSourceChange);
          if (alive) notice.textContent = source.title + ' · ' + labelFor(source);
        } catch (e) {
          if (alive) notice.textContent = e.message || 'Could not submit request.';
        } finally { if (button) button.disabled = false; }
      } },
      icon(explicit ? 'plus' : 'info'), !allowed && source.status === 'missing' ? 'Details only' : labelFor(source));
  }

  function showDiscovery(source) {
    closePreview();
    openTitle(ctx, source, onSourceChange);
  }

  function onSourceChange(updated) {
    if (!alive || !updated) return;
    if (requests) {
      // The detail dialog describes the entire show. Re-read each request's own season scope.
      void loadDiscovery(true);
      return;
    }
    // A request can cover one of several season scopes for the same show.
    for (const source of [...results, ...(activity.saved || []), ...(activity.fresh || [])]) {
      if (sameTitle(source, updated) && (!source.requestId || !updated.requestId || source.requestId === updated.requestId)) {
        Object.assign(source, updated);
      }
    }
    renderCatalog();
    void refreshActivity();
    schedulePoll();
  }

  function updateGenres() {
    const values = [...new Set([...(data?.genres || []), ...(data?.titles || []).flatMap(i => i.genres || []),
      ...results.flatMap(i => i.genres || []), ...[...(activity.saved || []), ...(activity.fresh || [])].flatMap(i => i.genres || [])])].sort((a, b) => a.localeCompare(b));
    genreSelect.replaceChildren(el('option', { value: '' }, 'All genres'), ...values.map(value => el('option', { value }, value)));
    if (genre && !values.includes(genre)) genreSelect.append(el('option', { value: genre }, genre));
    genreSelect.value = genre;
  }

  function mergedResults() {
    const normalize = text => String(text || '').toLowerCase().normalize('NFD').replace(/\p{M}/gu, '');
    const needle = normalize(query);
    const map = new Map();
    for (const item of data?.titles || []) if (normalize(titleOf(item)).includes(needle)) map.set(item.id, item);
    for (const source of results) {
      const item = fromSource(source);
      map.set(item.id, { ...map.get(item.id), ...item });
    }
    return [...map.values()];
  }

  async function refreshActivity() {
    if (!alive || !ctx.acquisition || activityBusy) return;
    activityBusy = true;
    clearTimeout(activityTimer);
    try {
      const next = await ctx.api(acquisitionPath + '/activity');
      if (!alive) return;
      ctx.lab = next.lab === true;
      ctx.seerrPilot = next.seerrPilot === true;
      ctx.permissions = next.permissions;
      ctx.labReady = true;
      renderLab();
      const refreshed = next.revision != null && data?.revision != null && next.revision !== data.revision;
      if (refreshed) {
        const page = await ctx.api('/api/video/browse');
        if (!alive) return;
        data = page;
        knownItems.clear();
        saved.clear();
        dismissed.clear();
        for (const group of [data.titles, data.featured, data.myList, data.continueWatching, data.nextUp, ...(data.rails || []).map(rail => rail.items)])
          for (const item of group || []) if (item?.id) knownItems.set(item.id, item);
        for (const item of data.myList || []) if (listId(item)) saved.add(listId(item));
        for (const id of data.dismissed || []) dismissed.add(id);
        const count = box.querySelector('.t-library-count');
        if (count) count.textContent = data.titles.filter(i => i.kind === 'movie').length + ' movies · ' +
          data.titles.filter(i => i.kind === 'show').length + ' shows';
        if (tab === 'home') { featuredIndex = 0; renderFeature(); }
        if (discovery || (query && !isList)) void loadDiscovery();
      }
      const changed = JSON.stringify(activity) !== JSON.stringify(next);
      activity = { saved: [], fresh: [], notifications: [], ...next };
      // Older servers without unified Settings still need their library shortcut.
      if (!ctx.household) {
        const adminLink = navigation.querySelector('a[href="#/watch/admin"]');
        if (activity.admin && !adminLink) navigation.append(el('a', { href: '#/watch/admin' }, 'Library admin'));
        if (!activity.admin) adminLink?.remove();
      }
      const unread = activity.notifications.filter(item => !item.read).length;
      const link = navigation.querySelector('a[href="#/watch/requests"]');
      if (link) {
        link.replaceChildren(...[document.createTextNode('Requests'), unread ? el('span', { class: 't-notification-badge', 'aria-label': `${unread} unread notifications` }, unread) : null].filter(Boolean));
      }
      if (requests && (changed || !inboxCleanup)) {
        inboxCleanup?.();
        inboxCleanup = mountInbox(ctx, inbox, activity, onSourceChange);
      }
      if (changed || refreshed) { updateGenres(); renderCatalog(); }
      schedulePoll();
    } catch { /* Activity is supplemental; keep the last successful snapshot. */ }
    finally {
      activityBusy = false;
      if (alive) activityTimer = setTimeout(refreshActivity, 30000);
    }
  }

  function schedulePoll() {
    clearTimeout(pollTimer);
    if (alive && [...results, ...(activity.saved || [])].some(inProgress)) pollTimer = setTimeout(() => loadDiscovery(true), ctx.lab ? 4000 : 15000);
  }

  async function loadDiscovery(refresh = false) {
    clearTimeout(pollTimer);
    const ticket = ++generation;
    let path = acquisitionPath + '/requests';
    if (!requests && !refresh) {
      const type = kind === 'tv' ? 'show' : kind;
      if (query) path = acquisitionPath + '/universal?' + new URLSearchParams({ q: query, kind: type });
      else path = acquisitionPath + '/browse?' + new URLSearchParams({ kind: type === 'all' ? 'movie' : type, row });
    }
    if (!refresh) {
      closePreview();
      results = [];
      if (query && !requests) renderCatalog();
      else catalog.replaceChildren(el('div', { class: 't-loading', role: 'status' },
        el('span', { class: 't-loading-dot', 'aria-hidden': 'true' }), 'Loading titles…'));
    }
    try {
      let response;
      if (!query && !requests && !refresh && kind === 'all') {
        const responses = await Promise.all(['movie', 'show'].map(type => ctx.api(acquisitionPath + '/browse?' + new URLSearchParams({ kind: type, row }))));
        response = { items: responses.flatMap(value => value.items || []) };
      } else response = await ctx.api(path);
      const items = response.items || [];
      if (!alive || ticket !== generation) return;
      if (!refresh) results = items;
      else {
        for (const updated of items) {
          const current = results.find(entry => sourceKey(entry) === sourceKey(updated));
          if (current) Object.assign(current, updated);
          else if (requests) results.unshift(updated);
        }
        void refreshActivity();
      }
      updateGenres();
      renderCatalog();
    } catch {
      if (!alive || ticket !== generation) return;
      if (query && !requests) {
        results = []; renderCatalog();
        notice.textContent = 'Online search is unavailable. Showing matching titles from your library.';
      } else if (!refresh) catalog.replaceChildren(emptyState('Couldn’t load titles', 'Check the connection and try again.',
        el('button', { class: 't-button t-button-glass', onclick: () => loadDiscovery() }, 'Try again')));
    } finally { if (alive && generation === ticket) schedulePoll(); }
  }

  function renderLab() {
    if (!discovery) return;
    if (!ctx.lab) { featureSlot.replaceChildren(); return; }
    featureSlot.replaceChildren(el('section', { class: 'tx-lab-banner', 'aria-label': 'Isolated acquisition lab' },
      el('p', { class: 'tx-eyebrow' }, 'ISOLATED ACQUISITION LAB'),
      el('h2', {}, requests ? 'Local demo requests' : 'A Trip to the Moon (1902)'),
      el('p', {}, 'Silent test pattern only · no film or public sources'),
      el('p', {}, requests ? 'Open the featured test title in Discover, request it explicitly, then follow approval and local demo preparation here.' : 'Test the request, administrator approval, local demo preparation and library scan workflow. Only this test title can be requested in this lab.'),
      requests ? el('a', { class: 'tx-button tx-primary', href: '#/watch/discover' }, 'Find test title in Discover')
        : el('button', { class: 'tx-button tx-primary', type: 'button', onclick: () => showDiscovery({ kind: 'movie', tmdb: '775', title: 'A Trip to the Moon', status: 'loading' }) }, 'View test title details')));
  }

  function renderDiscovery() {
    renderLab();
    ownedControl.hidden = !!query;
    sourceSelect.hidden = !!query;
    let items = query && !requests ? mergedResults() : results.map(fromSource);
    if (query && requests) items = items.filter(item => titleOf(item).toLowerCase().includes(query.toLowerCase()));
    if (!requests && !query && hideOwned) items = items.filter(item => !item.sourceCard?.playId && item.sourceCard?.status !== 'available');
    items = filtered(items);
    const label = items.length === 1 ? 'title' : 'titles';
    box.querySelector('.t-library-count').textContent = items.length + ' ' + label + (query ? ' matching “' + query + '”' : '');
    if (!items.length) {
      const empty = requests && reset.hidden;
      catalog.replaceChildren(emptyState(empty ? 'No requests yet' : 'No matching titles',
        empty ? 'Browse Discover to request a movie or TV show.' : 'Try a different search or change the filters.',
        empty ? el('a', { class: 't-button t-button-primary', href: '#/watch/discover' }, 'Discover titles', icon('right')) : null));
      return;
    }
    catalog.replaceChildren(el('section', { class: 't-results-grid', 'aria-label': requests ? 'My requests' : query ? 'Search results' : 'Discover titles' }, items.map(item => card(item))));
    updateSaved();
  }

  function queueSearch() {
    clearTimeout(searchTimer);
    clear.hidden = !search.value;
    if (ctx.acquisition && !requests && !isList) { generation++; clearTimeout(pollTimer); }
    searchTimer = setTimeout(runSearch, ctx.acquisition && !requests && !isList ? 380 : 120);
  }

  function runSearch() {
    clearTimeout(searchTimer);
    query = search.value.trim();
    clear.hidden = !search.value;
    notice.textContent = '';
    if ((discovery || query && ctx.acquisition && !isList) && !requests) {
      if (discovery) Object.assign(filters, { row, kind, query });
      if (data) void loadDiscovery();
      return;
    }
    if (!requests) { results = []; generation++; }
    renderCatalog();
  }
}

function emptyState(title, description, ...actions) {
  return el('section', { class: 't-empty' }, el('span', { class: 't-empty-spark', 'aria-hidden': 'true' }, '✦'),
    el('h2', {}, title), el('p', {}, description), el('div', { class: 't-empty-actions' }, actions));
}
