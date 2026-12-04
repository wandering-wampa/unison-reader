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

function posterCard(item) {
  const wrap = el('a', { class: 'v-poster', href: `#/watch/item/${encodeURIComponent(item.id)}` });
  const frame = el('div', { class: 'v-poster-frame' }, artImg(item.poster || item.backdrop, 360, 'v-poster-img', item.title));
  if (item.badge) frame.appendChild(el('span', { class: 'v-badge' }, item.badge));
  if (item.watched) frame.appendChild(el('span', { class: 'v-check', title: 'Watched' }, '✓'));
  else if (item.percent > 0 && item.percent < 100) {
    frame.appendChild(el('div', { class: 'v-bar-wrap' }, el('div', { class: 'v-bar-fill', style: `width:${item.percent}%` })));
  }
  wrap.append(
    frame,
    el('div', { class: 'v-poster-title' }, item.title),
    el('div', { class: 'v-poster-sub muted' }, item.year > 0 ? String(item.year) : (item.subtitle || '')),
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
  const style = ctx.getStyle ? ctx.getStyle() : (document.documentElement.dataset.style || 'default');
  if (style !== 'default') return renderStyledHome(home, style, ctx);
  const box = el('div', { class: 'v-page' });

  const cards = [home.continueTv, home.continueMovie].filter(Boolean);
  if (cards.length) {
    box.appendChild(el('section', { class: 'v-conts' }, cards.map(continueCard)));
  } else {
    box.appendChild(el('section', { class: 'v-empty-home' },
      el('div', { class: 'caption' }, 'THEATER'),
      el('h2', {}, 'Nothing in progress yet'),
      el('div', { class: 'v-ccard-actions' },
        el('a', { class: 'btn primary', href: '#/watch/movies' }, 'Browse Movies'),
        el('a', { class: 'btn outline', href: '#/watch/tv' }, 'TV Shows'),
      ),
    ));
  }

  if (home.recentlyAdded?.length) {
    box.appendChild(el('section', { class: 'v-section' },
      el('div', { class: 'v-sec-head' },
        el('span', { class: 'caption' }, 'RECENTLY ADDED'),
        el('a', { class: 'good', href: '#/watch/movies' }, 'All movies ›'),
      ),
      el('div', { class: 'v-rail' }, home.recentlyAdded.map(posterCard)),
    ));
  }

  const w = home.weekly || { watchMs: 0, episodesFinished: 0, moviesFinished: 0 };
  const statParts = [`This week · ${fmtDur(w.watchMs)} watching`];
  if (w.episodesFinished) statParts.push(`${w.episodesFinished} ${w.episodesFinished === 1 ? 'episode' : 'episodes'}`);
  if (w.moviesFinished) statParts.push(`${w.moviesFinished} ${w.moviesFinished === 1 ? 'movie' : 'movies'}`);

  box.append(
    el('a', { class: 'v-stats-line good', href: '#/watch/stats' }, `${statParts.join(' · ')}  ›`),
    el('a', { class: 'v-door', href: '#/watch/collections' },
      el('div', {},
        el('div', { class: 'caption' }, 'COLLECTIONS'),
        el('div', { class: 'v-door-main' }, `${home.collectionCount} collections · ${home.movieCount} movies · ${home.showCount} shows`),
      ),
      el('span', { class: 'muted' }, '›'),
    ),
  );

  for (const rail of (home.rails || [])) {
    if (!rail.items?.length) continue;
    box.appendChild(el('section', { class: 'v-section' },
      el('div', { class: 'v-sec-head' },
        el('span', { class: 'caption' }, rail.title.toUpperCase()),
        el('a', { class: 'good', href: `#/watch/collection/${encodeURIComponent(rail.id)}` }, 'Open collection ›'),
      ),
      el('div', { class: 'v-rail' }, rail.items.map(posterCard)),
    ));
  }
  ctx.show(box);
}

function renderStyledHome(home, style, ctx) {
  const cards = [home.continueTv, home.continueMovie].filter(Boolean);
  const first = cards[0] || null;
  const second = cards[1] || null;
  const w = home.weekly || { watchMs: 0, episodesFinished: 0, moviesFinished: 0 };
  const weekDur = fmtDur(w.watchMs);
  const box = el('div', { class: `v-page v-style-${style}` });

  const playHref = c => `#/watch/play/${encodeURIComponent(c.id)}?start=${c.positionMs || 0}`;
  const detailHref = c => c.kind === 'tv' && c.showId ? `#/watch/item/${encodeURIComponent(c.showId)}` : `#/watch/item/${encodeURIComponent(c.id)}`;

  const railSection = (title, href, linkLabel, items, artOnly = false) => el('section', { class: 'v-section' },
    el('div', { class: 'v-sec-head' },
      el('h2', { class: 'v-sec-title' }, title),
      el('a', { class: 'good', href }, linkLabel),
    ),
    el('div', { class: `v-rail ${artOnly ? 'v-rail-art' : ''}` }, items.map(it => {
      const card = posterCard(it);
      if (artOnly) card.classList.add('art-only');
      return card;
    })),
  );

  if (style === 'stage') {
    if (first) {
      box.appendChild(el('section', { class: 'st-web-hero' },
        artImg(first.artwork, 1440, 'st-web-hero-bg', first.title),
        el('div', { class: 'st-web-hero-scrim' }),
        el('div', { class: 'st-web-hero-row' },
          el('div', { class: 'st-web-hero-info' },
            el('div', { class: 'caption st-kicker' }, first.kind === 'tv' ? 'CONTINUE WATCHING · TV' : 'CONTINUE WATCHING · MOVIE'),
            el('h1', { class: 'st-web-title' }, first.title),
            el('div', { class: 'st-web-sub' }, [first.subtitle, `${fmtDur(first.remainingMs)} remaining`, `${first.percent}%`].filter(Boolean).join(' · ')),
            el('div', { class: 'v-track', style: 'max-width:340px' }, el('div', { class: 'v-track-fill', style: `width:${first.percent}%` })),
            el('div', { class: 'st-web-acts' },
              el('a', { class: 'btn primary', href: playHref(first) }, '▶ Resume'),
              el('a', { class: 'btn outline st-ghost-btn', href: detailHref(first) }, first.kind === 'tv' ? 'All Episodes' : 'Details'),
            ),
          ),
          el('div', { class: 'st-web-dock' },
            second ? el('a', { class: 'st-dock-card', href: playHref(second) },
              el('div', { class: 'st-dock-art' }, artImg(second.artwork, 480, 'v-thumb-img', second.title), el('div', { class: 'v-bar-wrap' }, el('div', { class: 'v-bar-fill', style: `width:${second.percent}%` }))),
              el('div', { class: 'st-dock-body' }, el('div', { class: 'caption st-kicker' }, 'UP NEXT'), el('b', {}, second.title), el('span', {}, `${fmtDur(second.remainingMs)} left · ${second.percent}%`)),
            ) : null,
            el('a', { class: 'st-dock-stat', href: '#/watch/stats' },
              el('div', { class: 'caption' }, 'THIS WEEK'),
              el('b', {}, weekDur),
              el('span', {}, `${w.episodesFinished} ep · ${w.moviesFinished} movies`),
            ),
          ),
        ),
      ));
    }
    if (home.recentlyAdded?.length) box.appendChild(railSection('Recently Added', '#/watch/movies', `All ${home.movieCount} movies ›`, home.recentlyAdded, true));
    for (const r of (home.rails || [])) if (r.items?.length) box.appendChild(railSection(r.title, `#/watch/collection/${encodeURIComponent(r.id)}`, 'Open collection ›', r.items, true));
    ctx.show(box);
    return;
  }

  if (style === 'index') {
    if (first) {
      box.appendChild(el('section', { class: 'ix-web-feature' },
        el('a', { class: 'ix-web-still', href: playHref(first) }, artImg(first.artwork, 960, 'v-thumb-img', first.title)),
        el('div', { class: 'ix-web-dossier' },
          el('div', { class: 'caption ix-kicker' }, `01 / CONTINUE ${first.kind === 'tv' ? 'TV' : 'MOVIE'} · ${first.percent}%`),
          el('h1', {}, first.title),
          el('div', { class: 'muted' }, [first.subtitle, `${fmtDur(first.remainingMs)} left`].filter(Boolean).join(' · ')),
          el('div', { class: 'v-track' }, el('div', { class: 'v-track-fill', style: `width:${first.percent}%` })),
          el('div', { class: 'v-ccard-actions', style: 'margin-top:8px' },
            el('a', { class: 'btn primary', href: playHref(first) }, '▶ RESUME'),
            el('a', { class: 'btn outline', href: detailHref(first) }, first.kind === 'tv' ? 'EPISODE INDEX' : 'DETAILS'),
          ),
          second ? el('a', { class: 'ix-web-second', href: playHref(second) },
            el('div', {}, el('div', { class: 'caption' }, `02 / ${second.kind === 'tv' ? 'TV' : 'MOVIE'} · ${second.percent}%`), el('b', {}, second.title)),
            el('span', { class: 'good' }, 'RESUME →'),
          ) : null,
        ),
      ));
    }
    box.appendChild(el('a', { class: 'ix-web-ticker', href: '#/watch/stats' },
      el('div', {}, el('b', {}, weekDur), el('span', { class: 'caption' }, 'THIS WEEK')),
      el('div', {}, el('b', {}, String(w.episodesFinished).padStart(2, '0')), el('span', { class: 'caption' }, 'EPISODES')),
      el('div', {}, el('b', {}, String(w.moviesFinished).padStart(2, '0')), el('span', { class: 'caption' }, 'MOVIES')),
      el('div', {}, el('b', {}, String(home.collectionCount).padStart(2, '0')), el('span', { class: 'caption' }, 'COLLECTIONS')),
    ));
    if (home.recentlyAdded?.length) {
      box.appendChild(el('section', { class: 'v-section' },
        el('div', { class: 'v-sec-head' }, el('span', { class: 'caption' }, 'RECENTLY ADDED · CONTACT SHEET'), el('a', { class: 'good', href: '#/watch/movies' }, `ALL ${home.movieCount} →`)),
        el('div', { class: 'v-grid' }, home.recentlyAdded.slice(0, 12).map(posterCard)),
      ));
    }
    for (const r of (home.rails || [])) if (r.items?.length) box.appendChild(railSection(r.title, `#/watch/collection/${encodeURIComponent(r.id)}`, 'OPEN →', r.items, false));
    ctx.show(box);
    return;
  }

  if (style === 'deck') {
    const mosaic = el('section', { class: 'dk-web-mosaic' });
    if (first) {
      mosaic.appendChild(el('article', { class: 'dk-tile dk-span-6 dk-art-tile' },
        el('a', { class: 'dk-art-box', href: playHref(first) }, artImg(first.artwork, 900, 'v-thumb-img', first.title)),
        el('div', { class: 'dk-tile-foot' },
          el('div', {}, el('div', { class: 'caption' }, first.kind === 'tv' ? 'CONTINUE · TV' : 'CONTINUE · MOVIE'), el('h2', {}, first.title), el('div', { class: 'muted' }, [first.subtitle, `${fmtDur(first.remainingMs)} left`].filter(Boolean).join(' · '))),
          el('a', { class: 'btn primary', href: playHref(first) }, '▶ Resume'),
        ),
      ));
    }
    if (second) {
      mosaic.appendChild(el('article', { class: 'dk-tile dk-span-3 dk-art-tile' },
        el('a', { class: 'dk-art-box sm', href: playHref(second) }, artImg(second.artwork, 520, 'v-thumb-img', second.title), el('div', { class: 'v-bar-wrap' }, el('div', { class: 'v-bar-fill', style: `width:${second.percent}%` }))),
        el('div', { class: 'dk-tile-body' }, el('div', { class: 'caption' }, `${second.kind === 'tv' ? 'TV' : 'MOVIE'} · ${second.percent}%`), el('h3', {}, second.title), el('div', { class: 'muted' }, `${fmtDur(second.remainingMs)} left`), el('a', { class: 'btn outline', href: playHref(second), style: 'margin-top:10px;text-align:center' }, '▶ Resume')),
      ));
    }
    const bars = [28, 64, 22, 86, 52, 100, 38];
    mosaic.appendChild(el('a', { class: 'dk-tile dk-span-3 dk-stat-tile', href: '#/watch/stats' },
      el('div', {}, el('div', { class: 'caption' }, 'WEEKLY WATCH TIME'), el('div', { class: 'dk-big-num' }, weekDur), el('div', { class: 'muted' }, `${w.episodesFinished} ep · ${w.moviesFinished} movies · ${home.collectionCount} lists`)),
      el('div', { class: 'dk-bars' }, bars.map((h, i) => el('i', { class: i % 2 === 1 ? 'hi' : '', style: `height:${h}%` }))),
    ));
    box.appendChild(mosaic);
    if (home.recentlyAdded?.length) box.appendChild(el('div', { class: 'dk-tile' }, railSection('Recently Added', '#/watch/movies', `All ${home.movieCount} ›`, home.recentlyAdded, false)));
    for (const r of (home.rails || [])) if (r.items?.length) box.appendChild(el('div', { class: 'dk-tile' }, railSection(r.title, `#/watch/collection/${encodeURIComponent(r.id)}`, 'Open collection ›', r.items, false)));
    ctx.show(box);
    return;
  }

  if (style === 'kinetic') {
    const left = el('div', { class: 'kn-console-left' },
      el('div', { class: 'caption' }, 'ACTIVE TRANSPORT DECKS'),
      ...cards.map((c, idx) => {
        const filled = Math.round((c.percent || 0) / 10);
        return el('article', { class: 'kn-tape-web' },
          el('div', { class: `kn-tape-bar ${idx === 0 ? 'on' : ''}` }),
          el('a', { class: 'kn-tape-thumb', href: playHref(c) }, artImg(c.artwork, 360, 'v-thumb-img', c.title)),
          el('div', { class: 'kn-tape-mid' },
            el('div', { class: 'caption' }, `CH.0${idx + 1} · ${c.kind === 'tv' ? 'TV' : 'MOVIE'} · ${c.percent}%`),
            el('b', {}, c.title.toUpperCase()),
            el('div', { class: 'muted kn-mono-sm' }, `${fmtDur(c.remainingMs)} LEFT`),
            el('div', { class: 'kn-blocks' }, Array.from({ length: 10 }, (_, i) => el('i', { class: i < filled ? 'on' : '' }))),
          ),
          el('a', { class: `kn-tape-go ${idx === 0 ? 'on' : ''}`, href: playHref(c), title: `Resume ${c.title}` }, '▶'),
        );
      }),
      el('a', { class: 'kn-telemetry', href: '#/watch/stats' },
        el('div', {}, el('span', { class: 'caption' }, 'WEEK TIME'), el('b', {}, weekDur)),
        el('div', {}, el('span', { class: 'caption' }, 'COMPLETED'), el('b', {}, `${w.episodesFinished}E · ${w.moviesFinished}M`)),
        el('div', {}, el('span', { class: 'caption' }, 'CATALOG'), el('b', {}, `${home.movieCount}M / ${home.showCount}TV`)),
        el('div', {}, el('span', { class: 'caption' }, 'LISTS'), el('b', {}, String(home.collectionCount))),
      ),
    );
    const right = el('div', { class: 'kn-console-right' });
    if (home.recentlyAdded?.length) {
      right.appendChild(el('section', { class: 'v-section' },
        el('div', { class: 'v-sec-head' }, el('span', { class: 'caption' }, 'RECENTLY ADDED // 16:9 FEED'), el('a', { class: 'good', href: '#/watch/movies' }, `ALL ${home.movieCount} →`)),
        el('div', { class: 'kn-still-grid' }, home.recentlyAdded.slice(0, 8).map(item =>
          el('a', { class: 'kn-still-card', href: `#/watch/item/${encodeURIComponent(item.id)}` },
            el('div', { class: 'kn-still-art' }, artImg(item.backdrop || item.poster, 480, 'v-thumb-img', item.title)),
            el('div', { class: 'kn-still-meta' }, el('span', { class: 'caption' }, [item.year > 0 ? item.year : '', item.badge].filter(Boolean).join(' · ')), el('b', {}, item.title)),
          ),
        )),
      ));
    }
    for (const r of (home.rails || [])) if (r.items?.length) right.appendChild(railSection(`${r.title.toUpperCase()} // PINNED`, `#/watch/collection/${encodeURIComponent(r.id)}`, 'OPEN →', r.items, false));
    box.appendChild(el('div', { class: 'kn-console' }, left, right));
    ctx.show(box);
    return;
  }

  if (style === 'atmos') {
    if (first) {
      box.appendChild(el('section', { class: 'at-web-hero' },
        artImg(first.artwork, 1440, 'st-web-hero-bg', first.title),
        el('div', { class: 'at-web-scrim' }),
        el('div', { class: 'at-web-row' },
          el('div', { class: 'at-web-glass' },
            el('div', { class: 'caption' }, first.kind === 'tv' ? 'CONTINUE WATCHING · TV' : 'CONTINUE WATCHING · MOVIE'),
            el('h1', {}, first.title),
            el('div', { class: 'at-web-sub' }, [first.subtitle, `${fmtDur(first.remainingMs)} remaining`].filter(Boolean).join(' · ')),
            el('div', { class: 'v-track' }, el('div', { class: 'v-track-fill', style: `width:${first.percent}%` })),
            el('div', { class: 'st-web-acts' },
              el('a', { class: 'btn primary', href: playHref(first) }, '▶ Resume'),
              el('a', { class: 'btn outline st-ghost-btn', href: detailHref(first) }, first.kind === 'tv' ? 'Episodes' : 'Details'),
            ),
          ),
          cards.length > 1 ? el('div', { class: 'at-web-switcher' },
            cards.map((c, idx) => el('a', { class: `at-sw-thumb ${idx === 0 ? 'on' : ''}`, href: playHref(c) },
              artImg(c.artwork, 360, 'v-thumb-img', c.title),
              el('span', {}, c.title),
            )),
          ) : null,
        ),
      ));
    }
    box.appendChild(el('a', { class: 'v-door at-glass-bar', href: '#/watch/stats' },
      el('div', {}, el('div', { class: 'caption' }, 'THIS WEEK IN THEATER'), el('div', { class: 'v-door-main' }, `${weekDur} · ${w.episodesFinished} ep · ${w.moviesFinished} movies · ${home.collectionCount} collections`)),
      el('span', { class: 'good' }, 'Stats ›'),
    ));
    if (home.recentlyAdded?.length) box.appendChild(railSection('Recently Added', '#/watch/movies', `All ${home.movieCount} ›`, home.recentlyAdded, false));
    for (const r of (home.rails || [])) if (r.items?.length) box.appendChild(railSection(r.title, `#/watch/collection/${encodeURIComponent(r.id)}`, 'Open collection ›', r.items, false));
    ctx.show(box);
    return;
  }

  // 6. LOUNGE: 50/50 split screening hero + compact "Also In Progress" & Pinned Collection strip
  if (first) {
    box.appendChild(el('section', { class: 'lg-web-hero' },
      el('a', { class: 'lg-web-art', href: playHref(first) }, artImg(first.artwork, 1100, 'v-thumb-img', first.title), el('div', { class: 'lg-web-vignette' })),
      el('div', { class: 'lg-web-editorial' },
        el('div', { class: 'caption lg-gold' }, `NOW SCREENING · ${first.kind === 'tv' ? 'TV' : 'MOVIE'} · ${first.percent}%`),
        el('h1', {}, first.title),
        el('div', { class: 'muted' }, [first.subtitle, `${fmtDur(first.remainingMs)} remaining`].filter(Boolean).join(' · ')),
        el('div', { class: 'v-track' }, el('div', { class: 'v-track-fill', style: `width:${first.percent}%` })),
        el('div', { class: 'v-ccard-actions', style: 'margin-top:8px' },
          el('a', { class: 'btn primary', href: playHref(first) }, '▶ Resume'),
          el('a', { class: 'btn outline', href: detailHref(first) }, first.kind === 'tv' ? 'Episodes' : 'Details'),
        ),
      ),
    ));
  }
  const midRow = el('div', { class: 'lg-web-mid' });
  if (second) {
    midRow.appendChild(el('article', { class: 'v-door lg-also' },
      el('div', { style: 'display:flex;align-items:center;gap:14px;min-width:0' },
        el('a', { class: 'v-ccard-thumb', href: playHref(second) }, artImg(second.artwork, 360, 'v-thumb-img', second.title)),
        el('div', { style: 'min-width:0' }, el('div', { class: 'caption lg-gold' }, `ALSO IN PROGRESS · ${second.percent}%`), el('h3', { class: 'v-ccard-title' }, second.title), el('div', { class: 'muted' }, `${fmtDur(second.remainingMs)} left`)),
      ),
      el('a', { class: 'btn outline', href: playHref(second) }, 'Resume'),
    ));
  }
  midRow.appendChild(el('a', { class: 'v-door lg-stat-card', href: '#/watch/stats' },
    el('div', {}, el('div', { class: 'caption lg-gold' }, 'THIS WEEK IN THEATER'), el('div', { class: 'v-door-main' }, `${weekDur} · ${w.episodesFinished} episodes · ${w.moviesFinished} movies`), el('div', { class: 'muted', style: 'font-size:12px' }, `${home.collectionCount} collections · ${home.movieCount} movies · ${home.showCount} shows`)),
    el('span', { class: 'lg-gold' }, '›'),
  ));
  box.appendChild(midRow);
  if (home.recentlyAdded?.length) box.appendChild(railSection('Recently Added', '#/watch/movies', `All ${home.movieCount} movies ›`, home.recentlyAdded, false));
  for (const r of (home.rails || [])) if (r.items?.length) box.appendChild(railSection(r.title, `#/watch/collection/${encodeURIComponent(r.id)}`, 'Open collection ›', r.items, false));
  ctx.show(box);
}

let catalogState = { movie: 'all', show: 'all' };

async function catalogView(kind, title, ctx) {
  ctx.setWatchTab(kind === 'movie' ? 'movies' : 'tv');
  const filter = catalogState[kind] || 'all';
  ctx.show(el('p', { class: 'muted' }, `Loading ${title}…`));
  const sort = filter === 'recent' ? 'added' : 'title';
  const unwatched = filter === 'unwatched' ? '&unwatched=1' : '';
  const ep = kind === 'movie' ? '/api/video/movies' : '/api/video/shows';
  const page = await ctx.api(`${ep}?sort=${sort}&limit=180${unwatched}`);

  const chips = el('div', { class: 'v-chips' },
    [['all', 'All'], ['unwatched', 'Unwatched'], ['recent', 'Recent']].map(([k, label]) =>
      el('button', {
        class: `v-chip ${filter === k ? 'on' : ''}`,
        onclick: () => { catalogState[kind] = k; catalogView(kind, title, ctx); },
      }, label),
    ),
  );

  const box = el('div', { class: 'v-page' },
    el('div', { class: 'v-head' },
      el('h1', {}, title),
      el('div', { class: 'muted' }, `${page.total} ${kind === 'movie' ? 'movies' : 'shows'}`),
    ),
    chips,
    page.items.length ? el('div', { class: 'v-grid' }, page.items.map(posterCard)) : el('p', { class: 'muted' }, 'Nothing here yet.'),
  );
  ctx.show(box);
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
    items.length ? el('div', { class: 'v-grid' }, items.map(posterCard)) : el('p', { class: 'muted' }, 'No matching movies or shows.'),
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
    el('div', { class: 'v-grid' }, d.items.map(posterCard)),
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
    d.versions?.[0]?.label || '',
    d.edition,
  ].filter(Boolean);

  const hero = el('div', { class: 'v-hero' },
    artImg(d.backdrop || d.still || d.poster, 1280, 'v-hero-bg', d.title),
    el('div', { class: 'v-hero-fade' }),
    el('div', { class: 'v-hero-inner' },
      d.clearLogo ? artImg(d.clearLogo, 540, 'v-clearlogo', d.title) : el('h1', {}, d.title),
      el('div', { class: 'muted v-hero-meta' }, metaParts.join(' · ')),
    ),
  );

  const actions = el('div', { class: 'v-detail-actions' });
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

    if (started) {
      actions.appendChild(el('button', {
        class: 'btn outline',
        onclick: () => { location.hash = `#/watch/play/${encodeURIComponent(d.id)}?start=0&version=${encodeURIComponent(selectedVersion)}`; },
      }, 'Start over'));
    }

    if ((d.versions?.length || 0) > 1) {
      const sel = el('select', { class: 'v-select', onchange: e => { selectedVersion = e.target.value; } },
        d.versions.map(v => el('option', { value: v.id }, `${v.label} (${v.container.toUpperCase()})`)),
      );
      actions.appendChild(sel);
    }

    actions.appendChild(el('button', {
      class: 'btn outline',
      onclick: async () => {
        await ctx.api(`/api/video/items/${encodeURIComponent(d.id)}/watched`, { method: 'PUT', body: { watched: !d.place?.watched } });
        detailView(id, ctx);
      },
    }, d.place?.watched ? 'Mark unwatched' : 'Mark watched'));
  }

  const box = el('div', { class: 'v-page v-detail' },
    el('a', { class: 'muted', href: d.kind === 'show' ? '#/watch/tv' : '#/watch/movies' }, d.kind === 'show' ? '‹ TV Shows' : '‹ Movies'),
    hero,
    actions,
    d.summary ? el('p', { class: 'v-summary' }, d.summary) : null,
    d.genres?.length ? el('div', { class: 'muted v-genres' }, d.genres.join(' · ')) : null,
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
