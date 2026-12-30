// Keep return points in memory for one signed-in viewer. The reader and the
// video player have their own keyboard handlers and own the screen while open.
const libraryNavigation = (() => {
  const routes = /^#\/(shelf|ebooks|audiobooks|comics|lists|stats|highlights|search|book|listen|podcast-listen)(?:\/|$)/;
  const groups = '.t-hero-actions, .t-hero-controls, .shelf-rail, .grid, .subnav, .chips, .actions, .controls, .chapters, .list, .sec-head-row nav, .book-sections';
  const controls = 'a[href],button,[role="button"][tabindex]';
  const places = new Map(), lastInRow = new WeakMap();
  let page, root, pending, last, owner, frame = 0;
  const visible = n => !n.disabled && !n.closest('[hidden], [inert]') && n.getClientRects().length;
  const buttons = row => [...row.querySelectorAll(controls)].filter(n => !n.disabled && !n.closest('[hidden], [role="menu"]'));
  const focus = node => {
    if (!node) return;
    node.focus({ preventScroll: true });
    node.scrollIntoView({ block: 'nearest', inline: 'nearest', behavior: 'instant' });
  };
  function remember(event) {
    if (!page || !root?.contains(event.target)) return;
    const control = event.target.closest(controls);
    if (!control || control.closest('dialog,[role="menu"]')) return;
    last = control;
    const row = control.closest(groups);
    if (row) lastInRow.set(row, control);
  }
  function point() {
    if (!last || !root.contains(last)) return null;
    const row = last.closest(groups) || root;
    const list = buttons(row);
    const offsets = [...root.querySelectorAll('.shelf-rail,.continue-track,.subnav')].map(n => n.scrollLeft);
    return { row: row.dataset.shelf, group: [...root.querySelectorAll(groups)].indexOf(row),
      link: last.getAttribute('href'), label: last.getAttribute('aria-label'),
      index: list.indexOf(last), offsets, top: window.scrollY,
      finished: root.querySelector('#finished-grid')?.hidden === false,
      season: root.querySelector('[data-podcast-season][aria-pressed="true"]')?.dataset.podcastSeason,
      panel: root.querySelector('.book-sections')?.querySelector('[aria-pressed="true"]')?.dataset.section };
  }
  function begin(hash, epoch, stack) {
    if (owner !== epoch) { reset(); owner = epoch; }
    const back = stack.length > 1 && stack.at(-2) === hash;
    if (page && root && page !== hash) {
      const saved = point();
      if (saved) {
        places.delete(page);
        places.set(page, saved);
        if (places.size > 32) places.delete(places.keys().next().value);
      }
    }
    frame++;
    page = routes.test(hash) && !hash.endsWith('/edit') ? hash : null;
    pending = page && back ? places.get(page) : null;
    root = last = null;
  }
  function reset() {
    places.clear();
    frame++;
    page = root = last = pending = null;
  }
  function shown(view) {
    if (!page) return;
    root = view;
    const saved = pending;
    pending = last = null;
    const ticket = ++frame;
    if (!saved) return;
    if (saved.finished) {
      const grid = view.querySelector('#finished-grid');
      if (grid) grid.hidden = false;
      view.querySelector('[aria-controls="finished-grid"]')?.setAttribute('aria-expanded', 'true');
    }
    requestAnimationFrame(() => {
      if (ticket !== frame || last || !view.isConnected) return;
      const rows = [...view.querySelectorAll(groups)];
      const row = (saved.row && rows.find(n => n.dataset.shelf === saved.row)) || rows[saved.group] || view;
      [...view.querySelectorAll('.shelf-rail,.continue-track,.subnav')].forEach((n, i) => {
        n.scrollTo({ left: saved.offsets[i] || 0, behavior: 'instant' });
      });
      window.scrollTo(0, saved.top);
      const list = buttons(row);
      const matches = n => saved.link ? n.getAttribute('href') === saved.link : saved.label && n.getAttribute('aria-label') === saved.label;
      const control = list.find(matches) || (saved.link && buttons(view).find(matches)) ||
        list[Math.min(saved.index, list.length - 1)] || document.querySelector('#nav a.on');
      focus(control);
    });
  }
  function key(event) {
    const { target, key } = event;
    if (!root || event.defaultPrevented || event.altKey || event.metaKey || event.ctrlKey || event.shiftKey ||
        !['ArrowLeft', 'ArrowRight', 'ArrowUp', 'ArrowDown', 'Home', 'End', 'Escape'].includes(key) ||
        target.closest('input,select,textarea,dialog,[role="menu"],[role="slider"],[contenteditable]')) return;
    const nav = document.querySelector('#nav');
    const inNav = nav.contains(target);
    if (!inNav && !root.contains(target)) return;
    const active = nav.querySelector('a.on') || nav.querySelector('a');
    if (key === 'Escape') {
      if (inNav) return;
      const submenu = root.querySelector('.subnav [aria-current="page"]');
      event.preventDefault();
      if (target.closest('.chapters')) focus(root.querySelector('.controls .play'));
      else if (target.closest('.book-panel')) focus(root.querySelector('.book-sections')?.querySelector('[aria-pressed="true"]'));
      else if (root.querySelector('.library-back')) root.querySelector('.library-back').click();
      else focus(submenu && !target.closest('.subnav') ? submenu : active);
      return;
    }
    const group = inNav ? nav : target.closest(groups);
    if (!group) return;
    let destination;
    const dir = key === 'ArrowLeft' || key === 'ArrowUp' ? -1 : 1;
    const vertical = key === 'ArrowUp' || key === 'ArrowDown';
    const tile = target.closest('.cardwrap,.card');
    const grid = group.classList.contains('grid');
    const list = group.matches('.list,.chapters');
    if (tile && (grid || group.classList.contains('shelf-rail'))) {
      const cell = tile.closest('.cardwrap') || tile;
      const adjacent = node => dir === 1 ? node.nextElementSibling : node.previousElementSibling;
      const link = n => n?.matches(controls) ? n : n?.querySelector(controls);
      if (key === 'Home' || key === 'End') destination = link(key === 'Home' ? group.firstElementChild : group.lastElementChild);
      else if (!vertical) {
        const next = adjacent(cell);
        if (next && (!grid || next.offsetTop === cell.offsetTop)) destination = link(next);
      } else if (grid) {
        // Inspect only the neighboring visual row, even in very large catalogs.
        let next = adjacent(cell);
        while (next && next.offsetTop === cell.offsetTop) next = adjacent(next);
        const y = next?.offsetTop;
        let distance = Infinity;
        while (next && next.offsetTop === y) {
          const delta = Math.abs(next.offsetLeft - cell.offsetLeft);
          if (delta < distance) { distance = delta; destination = link(next); }
          next = adjacent(next);
        }
      }
    } else if (list && target.closest('.pod-ep') && key.startsWith('Arrow')) {
      const episode = target.closest('.pod-ep');
      const choices = buttons(episode);
      const i = choices.indexOf(target.closest(controls));
      const sibling = dir > 0 ? episode.nextElementSibling : episode.previousElementSibling;
      destination = vertical ? sibling && buttons(sibling)[i] : choices[i + dir];
    } else if (list === vertical || key === 'Home' || key === 'End') {
      const choices = buttons(group);
      const i = choices.indexOf(target.closest(controls));
      destination = key === 'Home' ? choices[0] : key === 'End' ? choices.at(-1) : choices[i + dir];
    }
    if (!destination && vertical) {
      const rows = [nav, ...[...root.querySelectorAll(groups)].filter(row => {
        if (!visible(row)) return false;
        const strip = row.closest('.continue-track');
        if (!strip || row === group) return true;
        const bounds = strip.getBoundingClientRect(), item = row.closest('.t-hero').getBoundingClientRect();
        return item.left < bounds.left + bounds.width / 2 && item.right > bounds.left + bounds.width / 2;
      })];
      if (inNav && dir > 0 && last && root.contains(last) && visible(last)) destination = last;
      for (let i = rows.indexOf(group) + dir; !destination && rows[i]; i += dir) {
        const row = rows[i], prev = lastInRow.get(row);
        if (row === nav) destination = active;
        else if (prev && row.contains(prev) && visible(prev)) destination = prev;
        else destination = row.querySelector('[aria-pressed="true"],[aria-current="page"],.ch.on,.row.on,.primary,.play') || row.querySelector(controls);
      }
    }
    if (destination || !vertical) event.preventDefault();
    focus(destination);
  }
  document.addEventListener('focusin', remember);
  document.addEventListener('click', remember, true);
  document.addEventListener('keydown', key);
  return { begin, shown, reset, section: () => pending?.panel, season: () => pending?.season };
})();
