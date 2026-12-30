// Administration data is authorized by the server. Render server text as text only.
const BASE = '/api/video/library-admin';
const types = ['unmatched', 'duplicate', 'version', 'gap', 'match', 'deferred', 'safety', 'metadata'];
const list = value => Array.isArray(value) ? value.filter(item => item && typeof item === 'object') : [];
const number = value => Math.max(0, Number(value) || 0);
const count = value => number(value).toLocaleString();
function bytes(value) {
  if (value == null || !Number.isFinite(Number(value))) return 'Unavailable';
  let size = number(value), unit = 0;
  const units = ['B', 'KiB', 'MiB', 'GiB', 'TiB', 'PiB'];
  while (size >= 1024 && unit < units.length - 1) { size /= 1024; unit++; }
  return `${size.toLocaleString(undefined, { maximumFractionDigits: unit ? 1 : 0 })} ${units[unit]}`;
}
function time(value) {
  if (!value || !Number.isFinite(Number(value))) return 'Not available';
  const date = new Date(Number(value));
  return Number.isNaN(date.getTime()) ? 'Not available' : date.toLocaleString();
}
function age(value) {
  if (value == null) return 'Age unavailable';
  const seconds = Math.floor(number(value));
  return seconds >= 3600 ? `${Math.floor(seconds / 3600)}h ${Math.floor(seconds % 3600 / 60)}m` : seconds >= 60 ? `${Math.floor(seconds / 60)}m ${seconds % 60}s` : `${seconds}s`;
}
function el(tag, attrs = {}, ...children) {
  const node = document.createElement(tag);
  for (const [key, value] of Object.entries(attrs)) {
    if (value == null || value === false) continue;
    if (key === 'class') node.className = value;
    else if (key.startsWith('on')) node.addEventListener(key.slice(2), value);
    else node.setAttribute(key, value === true ? '' : String(value));
  }
  for (const child of children.flat(Infinity)) if (child != null && child !== false) node.append(child instanceof Node ? child : document.createTextNode(String(child)));
  return node;
}
const pill = (text, good = false) => el('span', { class: `la-pill${good ? ' la-good' : ''}` }, text);
const empty = text => el('p', { class: 'la-empty' }, text);
const heading = (title, detail) => el('div', { class: 'la-section-heading' }, el('h2', {}, title), detail ? el('p', {}, detail) : null);
const metric = (label, value, detail) => el('div', { class: 'la-metric' }, el('dt', {}, label), el('dd', {}, value), detail ? el('small', {}, detail) : null);

export async function renderLibraryAdmin(ctx) {
  let alive = true, loading = false, scanning = false, timer, data = null, filter = 'all';
  const page = el('div', { class: 'theater-page la-page' });
  const status = el('p', { class: 'la-notice', role: 'status', 'aria-live': 'polite' }, 'Opening library administration…');
  const snapshot = el('div', { class: 'la-snapshot' });
  const scan = el('button', { type: 'button', class: 'la-button la-primary', 'data-setting-id': 'library-scan', disabled: true, onclick: startScan }, 'Scan now');
  const refresh = el('button', { type: 'button', class: 'la-button', onclick: () => refreshData() }, 'Refresh');
  const updated = el('p', { class: 'la-updated' });
  const issues = el('div', { class: 'la-issue-list' });
  const issueCount = el('span', { class: 'la-count', role: 'status', 'aria-live': 'polite' });
  const select = el('select', { 'aria-label': 'Filter library issues', onchange: () => { filter = select.value; renderIssues(); } },
    el('option', { value: 'all' }, 'All issues'), types.map(type => el('option', { value: type }, type[0].toUpperCase() + type.slice(1))));
  const issueSection = el('section', { class: 'la-panel la-issues', 'data-setting-id': 'library-issues', 'aria-label': 'Library issues' },
    el('div', { class: 'la-section-heading la-issue-heading' }, el('h2', {}, 'Library issues'), issueCount, select), issues);
  const requests = el('section', { class: 'la-panel', 'aria-label': 'Request queue' }, heading('Request queue', 'Review acquisition requests in Theater.'), empty('Loading request queue…'), el('a', { class: 'la-link', href: '#/watch/requests' }, 'Manage requests →'));
  if (!ctx.embedded) page.append(el('nav', { class: 't-browse-bar', 'aria-label': 'Theater administration' }, el('div', { class: 't-nav' },
    el('a', { href: '#/watch' }, '← Theater'), el('a', { href: '#/watch/requests' }, 'Requests'), ctx.household?.admin ? el('a', { href: '#/watch/household' }, 'Household admin') : null, el('a', { href: '#/watch/admin', 'aria-current': 'page' }, 'Library admin'))));
  page.append(el('div', { class: 'la-content' }, el('header', { class: 'la-header' }, el('div', {}, el('p', { class: 't-eyebrow' }, 'UNISON THEATER · ADMINISTRATION'), el('h1', {}, 'Library control room'), el('p', { class: 'la-intro' }, 'A clear view of your collection, scans, and playback services.')),
      el('div', { class: 'la-actions' }, refresh, scan)), status, updated, snapshot));
  ctx.setWatchTab('admin');
  if (!ctx.embedded) document.body.classList.add('theater-browse');
  ctx.show(page);
  ctx.onLeave(() => { alive = false; clearTimeout(timer); if (!ctx.embedded) document.body.classList.remove('theater-browse'); });

  function renderIssues() {
    const all = list(data?.issues), selected = all.filter(issue => filter === 'all' || issue.type === filter);
    issueCount.textContent = `${count(selected.length)} of ${count(all.length)}`;
    issues.replaceChildren(...(selected.length ? selected.map(issue => el('article', { class: 'la-issue' },
      pill(issue.type || 'Other'), el('div', {}, el('h3', {}, issue.title || 'Library issue'), el('p', {}, issue.detail || 'No additional details.')))) : [empty(all.length ? 'No issues in this category.' : 'No library issues reported.')]));
  }
  function render() {
    scan.disabled = scanning || !!data.running;
    scan.textContent = scanning ? 'Queuing scan…' : data.running ? 'Scan in progress' : 'Scan now';
    updated.textContent = `Snapshot updated ${time(data.updated)} · Refreshes every ${data.running ? '5' : '15'} seconds`;
    const stats = el('dl', { class: 'la-metrics' }, metric('Media files', count(data.files), `${bytes(data.bytes)} on disk`), metric('Movies', count(data.movies)), metric('TV shows', count(data.shows), `${count(data.episodes)} episodes`), metric('Versions', count(data.versions)), metric('Sidecars', count(data.sidecars)), metric('Removals', data.protected ? 'Paused' : 'Guarded', 'Requires two healthy scans'));
    const schedule = el('section', { class: 'la-scan-strip', 'aria-label': 'Scan schedule' }, el('div', {}, pill(data.running ? 'Scanning now' : 'Scanner idle', !data.running), el('p', {}, data.running ? 'The current library scan is running.' : 'Your library is ready for its next scan.')),
      el('dl', {}, metric('Scan interval', data.intervalMinutes > 0 ? `${count(data.intervalMinutes)} min` : 'Not scheduled'), metric('Next scan', time(data.nextScan))));
    const history = el('section', { class: 'la-panel la-history' }, heading('Scan history', 'Recent changes and safety decisions.'));
    const rows = list(data.history);
    if (!rows.length) history.append(empty('No scans recorded yet.'));
    else {
      const table = el('table', {}, el('caption', { class: 'la-sr-only' }, 'Recent library scans'), el('thead', {}, el('tr', {}, ['Started / finished', 'Trigger', 'Files', 'Added', 'Removed', 'Changed', 'Deferred', 'Unchanged', 'Protected', 'Result'].map(label => el('th', { scope: 'col' }, label)))));
      table.append(el('tbody', {}, rows.map(row => el('tr', {}, el('td', {}, el('strong', {}, time(row.started)), el('small', {}, row.finished ? time(row.finished) : 'In progress')), el('td', {}, row.trigger || 'Unknown'),
        ['files', 'added', 'removed', 'changed', 'deferred', 'unchanged', 'protected'].map(key => el('td', {}, key === 'protected' ? (row[key] ? 'Yes' : 'No') : count(row[key]))), el('td', {}, row.error ? el('span', { class: 'la-error-text' }, row.error) : pill(row.finished ? 'Completed' : 'Running', !!row.finished))))));
      history.append(el('div', { class: 'la-table-scroll', tabindex: 0, role: 'region', 'aria-label': 'Scrollable scan history' }, table));
    }
    const gpu = data.gpu || {}, hardware = el('section', { class: 'la-panel' }, heading('Hardware acceleration', gpu.name || 'GPU telemetry'), pill(gpu.available ? 'Available' : 'Unavailable', !!gpu.available));
    if (gpu.available) {
      const load = value => value == null || !Number.isFinite(Number(value)) ? 'Unavailable' : `${Math.max(0, Math.min(100, Number(value))).toFixed(0)}%`;
      hardware.append(el('dl', { class: 'la-telemetry' }, metric('GPU load', load(gpu.load)), metric('Memory', gpu.memoryUsed == null ? 'Unavailable' : bytes(gpu.memoryUsed), gpu.memoryTotal == null ? 'Total unavailable' : `of ${bytes(gpu.memoryTotal)}`), metric('Encoder', load(gpu.encoder)), metric('Decoder', load(gpu.decoder))));
    } else hardware.append(empty('Hardware telemetry is not available. Playback may still use software processing.'));
    const health = el('section', { class: 'la-panel' }, heading('Service health'));
    const services = list(data.health);
    health.append(...(services.length ? services.map(service => el('div', { class: 'la-health-row' }, el('div', {}, el('h3', {}, service.name || 'Service'), el('p', {}, service.detail || 'No additional details.')), pill(service.ok ? 'Healthy' : 'Needs attention', !!service.ok))) : [empty('No service checks reported.')]));
    const sessions = list(data.sessions), playback = el('section', { class: 'la-panel' }, heading('Active playback', `${count(sessions.length)} active session${sessions.length === 1 ? '' : 's'}`));
    playback.append(...(sessions.length ? sessions.map(session => el('article', { class: 'la-session' }, el('div', { class: 'la-session-heading' }, el('h3', {}, session.title || 'Untitled playback'), pill(session.mode || 'Unknown mode')), el('dl', { class: 'la-session-details' }, metric('Video', session.video || 'Unavailable'), metric('Audio', session.audio || 'Unavailable'), metric('Encoder', session.encoder || 'Not in use'), metric('Session age', age(session.ageSeconds))))) : [empty('No active playback sessions.')]));
    renderIssues();
    snapshot.replaceChildren(schedule, stats, el('div', { class: 'la-columns' }, issueSection, requests), history, el('div', { class: 'la-columns' }, hardware, health), playback);
  }
  async function refreshRequests() {
    try {
      const queue = await ctx.api('/api/video/acquisition/admin');
      if (!alive) return;
      const items = list(queue?.items);
      requests.replaceChildren(heading('Request queue', 'Review acquisition requests in Theater.'), el('p', { class: 'la-queue-number' }, count(items.length)), el('p', { class: 'la-muted' }, items.length ? `request${items.length === 1 ? '' : 's'} awaiting review` : 'No requests need approval.'), el('a', { class: 'la-link', href: '#/watch/requests' }, 'Manage requests →'));
    } catch { if (alive) requests.replaceChildren(heading('Request queue'), empty('Request queue is currently unavailable.'), el('a', { class: 'la-link', href: '#/watch/requests' }, 'Open requests →')); }
  }
  async function refreshData() {
    if (!alive || loading) return;
    loading = true; refresh.disabled = true; clearTimeout(timer);
    let denied = false;
    try {
      const next = await ctx.api(BASE);
      if (!alive) return;
      if (!next || typeof next !== 'object' || Array.isArray(next)) throw new Error('Invalid snapshot');
      data = next; status.textContent = ''; render();
      await refreshRequests();
    } catch (error) {
      if (!alive) return;
      denied = [401, 403].includes(Number(error?.status || error?.statusCode));
      status.textContent = denied ? 'Administrator access is required to view library operations.' : data ? 'Refresh failed. Showing the last successful snapshot; retrying automatically.' : 'Library administration is unavailable. Use Refresh to try again.';
      if (denied) { data = null; snapshot.replaceChildren(); scan.disabled = true; updated.textContent = ''; }
    } finally {
      loading = false;
      if (alive) { refresh.disabled = false; if (!denied) timer = setTimeout(refreshData, data?.running ? 5000 : 15000); }
    }
  }
  async function startScan() {
    if (!alive || scanning || !data || data.running) return;
    scanning = true; scan.disabled = true; scan.textContent = 'Queuing scan…';
    try {
      const result = await ctx.api(BASE + '/scan', { method: 'POST', body: {} });
      if (!alive) return;
      status.textContent = result?.started ? 'Library scan queued.' : 'A scan is already queued or running.';
      await refreshData();
      if (alive && !status.textContent) status.textContent = result?.started ? 'Library scan queued.' : 'A scan is already queued or running.';
    } catch { if (alive) status.textContent = 'Could not queue a scan. Please try again.'; }
    finally { scanning = false; if (alive) { scan.disabled = !data || !!data.running; scan.textContent = data?.running ? 'Scan in progress' : 'Scan now'; } }
  }
  await refreshData();
}
