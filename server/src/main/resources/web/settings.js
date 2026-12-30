import { renderProfile } from '/watch-profile.js?v=8';

const personal = [
  ['account', 'Account'], ['playback', 'Playback'], ['subtitles', 'Subtitles'],
  ['home', 'Home & Discover'], ['appearance', 'Appearance'],
];
const administration = [
  ['users', 'Users'], ['devices', 'Devices'], ['library', 'Media library'],
  ['server', 'Server'], ['history', 'Activity & logs'],
];

const indexEntries = [
  // Account
  { section: 'account', targetId: 'account-switch', when: h => (h?.profiles?.length || 0) > 1, title: 'Switch user & profile', desc: 'Change active household profile or lock this device.', match: 'Switch user', tags: 'profile account identity who watching avatar lock' },
  { section: 'account', targetId: 'account-password', when: h => h?.ownAccount !== false, title: 'Change password', desc: 'Update your account password and sign out other devices.', match: 'Password', tags: 'password security credentials login' },
  { section: 'account', targetId: 'account-devices', title: 'Signed-in devices', desc: 'View browsers and apps signed into your account and sign them out.', match: 'Signed-in devices', tags: 'devices sessions tokens sign out logout browser' },
  // Playback
  { section: 'playback', title: 'Playback quality', desc: 'Choose starting video quality (Original, Adaptive, 1080p, 720p, 480p).', match: 'Playback quality', tags: 'video quality resolution bitrate transcode 1080p 720p 480p original adaptive' },
  { section: 'playback', title: 'Dynamic range (HDR / SDR)', desc: 'Use HDR on supported displays or prefer SDR.', match: 'Dynamic range', tags: 'hdr sdr tone map color video display' },
  { section: 'playback', title: 'Audio language', desc: 'Preferred two-letter audio track language code or original audio.', match: 'Audio language', tags: 'audio track dub voice language en fr es' },
  { section: 'playback', title: 'Autoplay next episode', desc: 'Continue to the next episode automatically when available.', match: 'Autoplay', tags: 'autoplay next episode binge continuous playback' },
  { section: 'playback', title: 'Next episode countdown', desc: 'Seconds before the next episode starts (3–30).', match: 'Next episode countdown', tags: 'countdown timer seconds up next delay' },
  { section: 'playback', title: 'Still watching prompt', desc: 'Ask whether to continue after a set number of episodes.', match: 'Still watching prompt', tags: 'still watching idle sleep prompt episodes' },
  { section: 'playback', title: 'Intro skipping', desc: 'Automatically skip intros marked by chapter data.', match: 'Intro skipping', tags: 'skip intro opening credits chapter' },
  { section: 'playback', title: 'Recap skipping', desc: 'Automatically skip recap chapters when playback begins.', match: 'Recap skipping', tags: 'skip recap previously on chapter' },
  // Subtitles
  { section: 'subtitles', title: 'Default subtitles', desc: 'Choose off, sidecar SRT/VTT subtitles, or embedded text fallback.', match: 'Default subtitles', tags: 'subtitles captions cc srt vtt sidecar embedded text' },
  { section: 'subtitles', title: 'Subtitle language', desc: 'Preferred two-letter subtitle language code (e.g. en, fr).', match: 'Subtitle language', tags: 'subtitle caption language code en fr es' },
  { section: 'subtitles', title: 'Caption font', desc: 'Choose sans serif, serif, or monospace for video captions.', match: 'Font', tags: 'caption subtitle font typeface sans serif monospace' },
  { section: 'subtitles', title: 'Caption size', desc: 'Scale video captions from 75% to 175%.', match: 'Size', tags: 'caption subtitle text size scale larger smaller' },
  { section: 'subtitles', title: 'Caption color', desc: 'Choose white, yellow, or cyan caption text.', match: 'Color', tags: 'caption subtitle color white yellow cyan' },
  { section: 'subtitles', title: 'Caption background', desc: 'Choose none, soft shadow, or black panel behind captions.', match: 'Background', tags: 'caption subtitle background shadow box readability' },
  { section: 'subtitles', title: 'Caption position', desc: 'Place captions at the bottom, middle, or top.', match: 'Position', tags: 'caption subtitle position bottom middle top placement' },
  // Home & Discover
  { section: 'home', title: 'Open Discover on', desc: 'Choose your starting Discover row (Trending, Popular, Upcoming, Personal).', match: 'Open Discover on', tags: 'discover trending popular upcoming personal default row' },
  { section: 'home', title: 'Spoiler blur', desc: 'Hide episode spoiler artwork and details until revealed.', match: 'Spoiler blur', tags: 'spoiler blur thumbnails hide preview episodes' },
  { section: 'home', title: 'Hide watched titles', desc: 'Remove watched titles from Theater suggestions.', match: 'Watched titles', tags: 'watched hide suggestions recommendations filter' },
  { section: 'home', title: 'Favorite genres', desc: 'Pick up to five favorite genres to tune recommendations.', match: 'Favorite genres', tags: 'genres favorites picks taste recommendations' },
  { section: 'home', title: 'Home rows & order', desc: 'Show, hide, reorder, or reset Theater home screen rails.', match: 'Home rows', tags: 'home rows rails reorder continue watching up next my list reset' },
  // Appearance
  { section: 'appearance', targetId: 'appearance-color', title: 'Color mode (Light / Dark / System)', desc: 'Switch between System, Light, and Dark modes across devices.', match: 'COLOR MODE', tags: 'color mode theme light dark system night room reading room' },
  { section: 'appearance', targetId: 'appearance-style', title: 'Theme & layout (App style)', desc: 'Choose Default, Stage, Index, Deck, Kinetic, Atmos, or Lounge.', match: 'THEME & LAYOUT', tags: 'app style theme layout default stage index deck kinetic atmos lounge' },
  // Administration: Users
  { section: 'users', admin: true, targetId: 'users-list', title: 'Users & household profiles', desc: 'Add users, or choose Edit on a user for roles, PINs, and kids content limits.', match: 'Add user', tags: 'users household members roles admin kids pin parental rating' },
  { section: 'users', admin: true, targetId: 'users-list', title: 'Request permissions & weekly limits', desc: 'Select Edit on a user to configure movies, shows, seasons, 4K, approval, and weekly limits.', match: 'Edit', tags: 'requests permissions movies shows seasons 4k approve weekly quota limit' },
  { section: 'users', admin: true, targetId: 'users-list', title: 'Clear history, reset data & delete user', desc: 'Select Edit on a user to clear viewing history, reset data, sign out everywhere, or delete the user.', match: 'Edit', tags: 'clear history reset data delete remove sign out everywhere' },
  // Administration: Devices
  { section: 'devices', admin: true, targetId: 'devices-access', title: 'Shared device access & revoke', desc: 'Manage which household users share a device or revoke device sessions.', match: 'Additional users', tags: 'devices shared access revoke sign out streams lock tv' },
  // Administration: Media library
  { section: 'library', admin: true, targetId: 'library-scan', title: 'Scan media library', desc: 'Trigger a Theater movie/TV scan and inspect scan status and history.', match: 'Scan now', tags: 'scan movies tv media library refresh index history' },
  { section: 'library', admin: true, targetId: 'library-issues', title: 'Media issues & telemetry', desc: 'Check unmatched titles, missing artwork, GPU transcoding, and active streams.', match: 'Library issues', tags: 'issues errors artwork probe nvenc gpu transcode telemetry streams' },
  // Administration: Server
  { section: 'server', admin: true, targetId: 'server-rescan', title: 'Rescan books, audiobooks & comics', desc: 'Rescan Calibre, audiobook, comic, and podcast folders.', match: 'Rescan the library', tags: 'rescan scan books ebooks audiobooks calibre comics podcasts library' },
  { section: 'server', admin: true, targetId: 'server-pairing', title: 'Book & audiobook pairing', desc: 'Pair unpaired audiobooks and ebooks or mark books audio-only.', match: 'Pairing', tags: 'pairing pair sync missing half audio only ebook audiobook' },
  { section: 'server', admin: true, targetId: 'server-backup', title: 'Database backup', desc: 'Check latest backup timestamp or create a database backup now.', match: 'Back up the database now', tags: 'backup database sqlite catalog restore snapshot' },
  // Administration: Activity & logs
  { section: 'history', admin: true, targetId: 'history-activity', title: 'Account activity & server logs', desc: 'Review sign-ins, household events, server audit logs, and request decisions.', match: 'Account activity', tags: 'activity logs audit history sign-in failed requests decisions' },
];

function element(tag, className, text) {
  const node = document.createElement(tag);
  if (className) node.className = className;
  if (text) node.textContent = text;
  return node;
}

export async function renderSettings(ctx, initial) {
  ctx.setWatchTab('settings');
  const page = element('div', 'wp-page settings-page');
  const sidebar = element('nav', 'settings-sidebar');
  sidebar.setAttribute('aria-label', 'Settings categories');
  const fromLibrary = ctx.settingsOrigin === 'library';
  const back = element('a', 'wp-back', fromLibrary ? '← Library' : '← Theater');
  back.href = fromLibrary ? '#/shelf' : '#/watch';
  sidebar.append(back, element('h1', '', 'Settings'));

  const searchWrap = element('div', 'settings-search');
  const searchInput = element('input', 'wp-input settings-search-input');
  searchInput.type = 'search';
  searchInput.placeholder = 'Search settings…';
  searchInput.setAttribute('aria-label', 'Search settings');
  searchInput.autocomplete = 'off';
  const searchClear = element('button', 'settings-search-clear', '×');
  searchClear.type = 'button';
  searchClear.setAttribute('aria-label', 'Clear settings search');
  searchClear.hidden = true;
  searchWrap.append(searchInput, searchClear);
  sidebar.append(searchWrap);

  const content = element('section', 'settings-content');
  const heading = element('h2', 'settings-title');
  heading.id = 'settings-section-title';
  heading.tabIndex = -1;
  const searchResults = element('div', 'settings-search-results');
  searchResults.hidden = true;
  const section = element('div', 'settings-section');
  content.append(heading, searchResults, section);
  page.append(sidebar, content);

  const entries = new Map();
  const labels = new Map([...personal, ...administration]);
  let generation = 0, disposed = false, preferences, activeId = 'account';
  const cleanups = new Set();
  function leavePanel() {
    generation++;
    for (const cleanup of cleanups) cleanup();
    cleanups.clear();
  }
  ctx.onLeave(() => { disposed = true; leavePanel(); });
  function addGroup(label, items) {
    const group = element('div', 'settings-group');
    group.append(element('h2', 'wp-kicker', label));
    for (const [id, title] of items) {
      const button = element('button', 'settings-link', title);
      button.type = 'button';
      button.setAttribute('aria-controls', 'settings-section-title');
      button.setAttribute('aria-current', 'false');
      button.addEventListener('click', () => {
        if (searchInput.value) clearSearch(false);
        return open(id);
      });
      entries.set(id, button);
      group.append(button);
    }
    sidebar.append(group);
  }
  addGroup('Personal', personal);
  if (ctx.household.admin) addGroup('Administration', administration);
  ctx.show(page);

  const getSearchable = () => indexEntries.filter(item =>
    (!item.admin || ctx.household.admin) &&
    entries.has(item.section) &&
    (!item.when || item.when(ctx.household)),
  );

  function resolveTarget(panel, targetSpec) {
    if (!targetSpec || !panel) return null;
    if (targetSpec.targetId) {
      const byId = panel.querySelector?.(`[data-setting-id="${targetSpec.targetId}"]`);
      if (byId) return byId;
    }
    if (targetSpec.match) {
      const needle = targetSpec.match.toLowerCase();
      const candidates = [...(panel.querySelectorAll?.('h2, h3, .caption, legend, summary, button, a, label') || [])];
      const hit = candidates.find(el => el.textContent && el.textContent.trim().toLowerCase().includes(needle));
      if (hit) return hit.closest?.('.wp-row, .panel, .wp-card, fieldset') || hit;
    }
    return null;
  }

  function isFocusableControl(node) {
    if (!node || node.disabled || node.hidden || node.closest?.('[hidden]')) return false;
    if (node.offsetParent === null) return false;
    const tag = (node.tagName || node.tag || '').toLowerCase();
    if (tag === 'input' || tag === 'select' || tag === 'button') return true;
    if (tag === 'a' && node.getAttribute?.('href')) return true;
    return false;
  }

  function findFocusable(target) {
    if (isFocusableControl(target)) return target;
    const controls = target.querySelectorAll?.('input, select, button, a[href]') || [];
    for (const control of controls) {
      if (isFocusableControl(control)) return control;
    }
    return null;
  }

  function highlightMatch(panel, targetSpec) {
    if (!targetSpec || !panel.isConnected) return false;
    const target = resolveTarget(panel, targetSpec);
    if (!target) return false;
    panel.dataset.lastMatched = targetSpec.targetId || targetSpec.match || '';
    target.scrollIntoView?.({ behavior: 'smooth', block: 'center' });
    target.classList?.remove('settings-flash');
    void target.offsetWidth;
    target.classList?.add('settings-flash');
    const control = findFocusable(target);
    if (control) control.focus?.({ preventScroll: true });
    setTimeout(() => target.classList?.remove('settings-flash'), 1800);
    return true;
  }

  function clearSearch(restoreTitle = true) {
    searchInput.value = '';
    searchClear.hidden = true;
    searchResults.hidden = true;
    searchResults.replaceChildren();
    section.hidden = false;
    for (const button of entries.values()) button.classList.remove('dim');
    if (restoreTitle && entries.has(activeId)) heading.textContent = entries.get(activeId).textContent;
  }

  function findMatches(raw) {
    const terms = raw.trim().toLowerCase().split(/\s+/).filter(Boolean);
    if (!terms.length) return [];
    return getSearchable().filter(item => {
      const hay = `${item.title} ${item.desc} ${labels.get(item.section) || ''} ${item.tags}`.toLowerCase();
      return terms.every(term => hay.includes(term));
    });
  }

  function renderSearch() {
    const q = searchInput.value.trim();
    searchClear.hidden = !q;
    if (!q) {
      clearSearch(true);
      return;
    }
    const matches = findMatches(q);
    const matchedSections = new Set(matches.map(m => m.section));
    for (const [key, button] of entries) {
      button.classList.toggle('dim', !matchedSections.has(key));
    }
    heading.textContent = `Search settings`;
    section.hidden = true;
    searchResults.hidden = false;
    if (!matches.length) {
      const hintCatalog = [
        ['subtitles', 'subtitles'],
        ['Dynamic range', 'HDR'],
        ['Color mode', 'dark mode'],
        ['Change password', 'password'],
        ['Book & audiobook pairing', 'pairing'],
        ['Database backup', 'backup'],
        ['Spoiler blur', 'spoiler blur'],
        ['Playback quality', 'quality'],
      ];
      const available = getSearchable();
      const hints = hintCatalog
        .filter(([needle]) => available.some(item => item.title.toLowerCase().includes(needle.toLowerCase())))
        .map(([, label]) => label)
        .slice(0, 6);
      const hintText = hints.length
        ? `Try terms like ${hints.length > 1 ? `${hints.slice(0, -1).join(', ')}, or ${hints[hints.length - 1]}` : hints[0]}.`
        : 'Try a different keyword.';
      searchResults.replaceChildren(
        element('div', 'wp-card settings-search-empty', ''),
      );
      searchResults.firstElementChild.append(
        element('p', '', `No settings match “${q}”.`),
        element('p', 'muted', hintText),
      );
      return;
    }
    const list = element('div', 'settings-search-list');
    for (const item of matches) {
      const btn = element('button', 'settings-search-hit');
      btn.type = 'button';
      const top = element('div', 'settings-search-hit-top');
      top.append(
        element('strong', '', item.title),
        element('span', 'settings-search-badge', labels.get(item.section) || item.section),
      );
      btn.append(top, element('p', '', item.desc));
      btn.addEventListener('click', () => {
        clearSearch(false);
        return open(item.section, { targetId: item.targetId, match: item.match });
      });
      list.append(btn);
    }
    const count = element('p', 'muted settings-search-count', `${matches.length} ${matches.length === 1 ? 'setting' : 'settings'} found`);
    searchResults.replaceChildren(count, list);
  }

  searchInput.addEventListener('input', renderSearch);
  searchInput.addEventListener('keydown', event => {
    if (event.key === 'Escape') {
      if (searchInput.value) {
        event.preventDefault();
        clearSearch(true);
      }
    } else if (event.key === 'Enter' && searchInput.value.trim()) {
      const first = findMatches(searchInput.value)[0];
      if (first) {
        event.preventDefault();
        clearSearch(false);
        return open(first.section, { targetId: first.targetId, match: first.match });
      }
    }
  });
  searchClear.addEventListener('click', () => {
    clearSearch(true);
    searchInput.focus();
  });

  async function open(id, focusMatch = null, opts = {}) {
    if (disposed || !entries.has(id)) return;
    activeId = id;
    leavePanel();
    const ticket = generation;
    const current = () => !disposed && generation === ticket;
    for (const [key, button] of entries) {
      if (key === id) button.setAttribute('aria-current', 'page');
      else button.removeAttribute('aria-current');
    }
    heading.textContent = entries.get(id).textContent;
    history.replaceState(null, '', '#/watch/settings/' + id);
    const panel = element('div', 'settings-panel');
    section.replaceChildren(panel);
    if (!focusMatch && !opts.skipHeadingFocus) {
      window.scrollTo(0, 0);
      heading.focus({ preventScroll: true });
    }
    const local = {
      ...ctx, embedded: true,
      show: node => { if (current()) panel.replaceChildren(node); },
      onLeave: fn => { if (current()) cleanups.add(fn); else fn(); },
      updateHousehold: h => {
        if (!current()) return;
        ctx.household = h;
        ctx.updateHousehold(h);
      },
    };
    try {
      const index = personal.slice(1, 4).findIndex(([key]) => key === id);
      if (index >= 0) {
        // Keep the form mounted in memory while another section is open, including unsaved edits.
        preferences ??= renderProfile({
          ...local,
          revealPreference: async (i, target) => {
            const tabId = personal[i + 1][0];
            if (entries.get(tabId).getAttribute('aria-current') !== 'page') {
              await open(tabId, null, { skipHeadingFocus: true });
            }
            if (!disposed && target?.isConnected) target.focus?.({ preventScroll: true });
          },
        }).catch(error => { preferences = null; throw error; });
        const view = await preferences;
        if (!current()) return;
        view.select(index);
        panel.append(view.form);
      } else if (id === 'appearance' || id === 'account') {
        await ctx.accountView(panel, id);
      } else if (ctx.household.admin) {
        if (id === 'server') await ctx.adminView(panel);
        else if (id === 'library') {
          const library = await import('/library-admin.js?v=5');
          if (current()) await library.renderLibraryAdmin(local);
        } else {
          const household = await import('/household.js?v=7');
          if (current()) await household.renderHousehold(local, id);
        }
      }
      if (current() && focusMatch) {
        const spec = typeof focusMatch === 'string' ? { match: focusMatch } : focusMatch;
        if (typeof requestAnimationFrame === 'function') requestAnimationFrame(() => highlightMatch(panel, spec));
        else highlightMatch(panel, spec);
      }
    } catch (error) {
      if (current()) panel.replaceChildren(element('p', 'wp-error', error.message || 'Could not load settings.'));
    }
  }
  const destination = { accounts: 'users', profiles: 'users' }[initial] || initial;
  await open(entries.has(destination) ? destination : 'account');
}
