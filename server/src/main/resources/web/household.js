const base = '/api/household';
const colors = ['teal', 'sunset', 'violet', 'ocean', 'forest', 'rose'];

function el(tag, attrs, ...children) {
  const node = document.createElement(tag);
  for (const [key, value] of Object.entries(attrs)) {
    if (value == null || value === false) continue;
    if (key === 'class') node.className = value;
    else if (key.startsWith('on')) node.addEventListener(key.slice(2), value);
    else node.setAttribute(key, value === true ? '' : String(value));
  }
  for (const child of children.flat()) {
    if (child != null && child !== false) node.append(child instanceof Node ? child : document.createTextNode(String(child)));
  }
  return node;
}

const link = (href, text) => el('a', { href }, text);
const button = (text, onclick) => el('button', { type: 'button', class: 'btn outline', onclick }, text);
const input = (name, attrs = {}) => el('input', { class: 'wp-input', name, ...attrs });
const pinInput = () => input('pin', { type: 'password', inputmode: 'numeric', pattern: '[0-9]{4,8}', maxlength: 8, autocomplete: 'off' });
const field = (title, control) => el('label', { class: 'hh-field' }, title, control);
const check = (title, name, checked = false) => el('label', { class: 'hh-check' }, el('input', { type: 'checkbox', name, checked }), title);
const select = (name, current, values) => el('select', { class: 'wp-input', name },
  values.map(value => el('option', { value, selected: current === value }, value === 'ALL' ? 'All ratings' : value)));
const badge = user => el('span', { class: 'wp-avatar ' + user.avatar, 'aria-hidden': 'true' }, user.name.slice(0, 1).toUpperCase());
const date = value => value ? new Date(value).toLocaleString() : '';
const post = (ctx, route, body) => ctx.api(base + route, { method: 'POST', body });

function formFor(title, submit, save) {
  const error = el('p', { class: 'wp-error', role: 'alert' });
  const action = el('button', { type: 'submit', class: 'btn primary' }, submit);
  const fields = el('div', { class: 'hh-fields' });
  const form = el('form', { class: 'wp-card hh-form', onsubmit: async event => {
    event.preventDefault();
    if (action.disabled) return;
    action.disabled = true;
    error.textContent = '';
    try { await save(form.elements); }
    catch (e) { error.textContent = e.message || 'Please try again.'; }
    finally { action.disabled = false; }
  } }, el('h2', {}, title), fields, error, action);
  return { form, fields };
}

function picker(ctx, page) {
  const state = ctx.household;
  if (state.activeId) throw new Error('Lock the current user before switching.');
  const grid = el('div', { class: 'hh-grid' });
  const panel = el('div', { class: 'hh-panel' });
  const remember = check('Remember this user on this device', 'remember', state.remember);
  function choose(user) {
    const { form, fields } = formFor(user.name, 'Watch now', async controls => {
      try {
        await post(ctx, '/select', { id: user.id, pin: controls.pin?.value || '', remember: state.profiles.length === 1 || remember.querySelector('input').checked });
        ctx.changed(true);
      } finally { if (controls.pin) controls.pin.value = ''; }
    });
    if (user.locked) {
      const pin = pinInput();
      pin.required = true;
      fields.append(field('User PIN', pin));
    }
    if (state.profiles.length > 1) fields.append(remember);
    panel.replaceChildren(form);
    if (state.canRecover && user.primary && user.locked) panel.append(button('Forgot PIN?', () => recover(user)));
    (form.querySelector('input[type="password"]') || form.querySelector('button')).focus();
  }
  function recover(user) {
    const { form, fields } = formFor('Reset owner PIN', 'Reset PIN', async controls => {
      try {
        await post(ctx, '/recover', { password: controls.password.value, pin: controls.pin.value });
        choose(user);
      } finally { controls.password.value = controls.pin.value = ''; }
    });
    fields.append(field('Account password', input('password', { type: 'password', autocomplete: 'current-password', required: true })),
      field('New PIN · 4–8 digits', pinInput()));
    form.querySelector('input[name="pin"]').required = true;
    panel.replaceChildren(form, button('Cancel', () => choose(user)));
    form.querySelector('input').focus();
  }
  for (const p of state.profiles) {
    grid.append(el('button', { class: 'hh-tile', type: 'button', onclick: () => choose(p) },
      badge(p), el('strong', {}, p.name), el('small', {}, [p.policy?.kids && 'Kids', p.locked && 'PIN required'].filter(Boolean).join(' · '))));
  }
  page.append(el('h1', {}, 'Who’s watching?'), grid, panel, button('Sign out here', ctx.signOut));
}

function editor(ctx, page, user, back) {
  const self = user?.id === ctx.household.activeId;
  const data = user?.policy || {
    kids: false, movieRating: 'ALL', tvRating: 'ALL', unrated: true,
    movies: true, shows: true, seasons: true, weekly: -1,
  };
  const { form, fields } = formFor(user ? 'Edit ' + user.name : 'Add user', 'Save user', async controls => {
    const policy = { ...data };
    for (const control of controls) {
      if (!control.name || !control.closest('fieldset')) continue;
      if (['allow', 'deny'].includes(control.name)) policy[control.name] = control.value.split(/[,\s]+/).filter(Boolean);
      else if (control.type === 'checkbox') policy[control.name] = control.checked;
      else if (control.type === 'number') policy[control.name] = Number(control.value);
      else policy[control.name] = control.value;
    }
    if (controls.role.value === 'admin' && (policy.kids || policy.deny?.length ||
        policy.movieRating !== 'ALL' || policy.tvRating !== 'ALL' || !policy.unrated)) {
      throw new Error('Admins must have unrestricted viewing permissions.');
    }
    const body = {
      id: user?.id || 0, username: controls.username.value.trim(), name: controls.displayName.value.trim(),
      avatar: controls.avatar.value, role: controls.role.value, policy,
    };
    if (controls.password?.value) body.password = controls.password.value;
    if (controls.pin.value || controls.removePin?.checked) body.pin = controls.removePin?.checked ? '' : controls.pin.value;
    try {
      const updated = await post(ctx, '/users', body);
      if (updated.activeId !== ctx.household.activeId || updated.admin !== ctx.household.admin) return ctx.changed();
      ctx.household = updated;
      ctx.updateHousehold?.(updated);
      await back();
    } finally {
      controls.pin.value = '';
      if (controls.password) controls.password.value = '';
    }
  });
  const owner = user?.id === 1;
  const username = input('username', { minlength: 2, maxlength: 40, value: user?.username || '', autocomplete: 'off', readonly: owner, required: true });
  const role = select('role', user?.role || 'member', ['member','admin']);
  for (const option of role.children) option.textContent = option.value === 'admin' ? 'Administrator' : 'Member';
  role.disabled = self || owner;
  const pin = pinInput();
  fields.append(field('Username', username),
    field('Display name · defaults to username', input('displayName', { value: user?.name || '', maxlength: 80 })),
    field('Role', role), field('Avatar color', select('avatar', user?.avatar || 'teal', colors)));
  if (self) fields.append(link('#/watch/settings/account', 'Change my password in Account'));
  else {
    const password = input('password', { type: 'password', minlength: 8, autocomplete: 'new-password', required: !user });
    const caption = !user ? 'Password · at least 8 characters' : user.hasPassword ? 'New password · leave empty to keep' : 'Set a sign-in password';
    fields.append(field(caption, password));
  }
  fields.append(field(user?.locked ? 'Replace PIN · leave blank to keep' : 'PIN · 4–8 digits', pin));
  if (user?.locked) {
    const remove = check('Remove PIN if permitted', 'removePin');
    remove.querySelector('input').addEventListener('change', e => {
      pin.disabled = e.target.checked;
      if (pin.disabled) pin.value = '';
    });
    fields.append(remove);
  }
  fields.append(el('p', { class: 'muted' }, 'The password signs in a device. A PIN unlocks the user on a shared device. All adults on a shared device need a PIN.'));
  if (!self && !owner) {
    const kids = check('Kids viewing limits', 'kids', data.kids);
    const movie = select('movieRating', data.movieRating || 'PG', ['G','PG','PG-13','R','NC-17','ALL']);
    const tv = select('tvRating', data.tvRating || 'TV-PG', ['TV-Y','TV-Y7','TV-G','TV-PG','TV-14','TV-MA','ALL']);
    const unrated = check('Include unrated titles', 'unrated', data.unrated);
    const ratings = el('fieldset', {}, el('legend', {}, 'Viewing limits'), kids,
      field('Movie ceiling', movie), field('TV ceiling', tv), unrated,
      field('Always allow', input('allow', { value: (data.allow || []).join(', '), placeholder: 'movie:123, show:456' })),
      field('Always block', input('deny', { value: (data.deny || []).join(', '), placeholder: 'show:789' })),
      el('small', {}, 'Use comma-separated title IDs. The example format uses TMDB numbers.'));
    fields.append(ratings);
    const childBox = kids.querySelector('input');
    function applyLimits(child) {
      movie.value = child ? 'PG' : 'ALL';
      tv.value = child ? 'TV-PG' : 'ALL';
      unrated.querySelector('input').checked = !child;
      for (const key of ['movies','shows','seasons']) form.elements[key].checked = !child;
      form.elements.weekly.value = child ? '0' : '-1';
      if (child) { form.elements.approve.checked = false; form.elements.fourK.checked = false; }
    }
    childBox.addEventListener('change', () => applyLimits(childBox.checked));
    role.addEventListener('change', () => {
      const elevated = role.value === 'admin';
      if (elevated) {
        childBox.checked = false;
        applyLimits(false);
        form.elements.deny.value = '';
        form.elements.approve.checked = true;
      }
      if (!elevated) form.elements.approve.checked = user?.role !== 'admin' && !!data.approve;
      ratings.hidden = elevated;
    });
    ratings.hidden = user?.role === 'admin';
  }
  const permissions = el('fieldset', {}, el('legend', {}, 'Request permissions'),
      check('Movies', 'movies', data.movies), check('Whole shows', 'shows', data.shows),
      check('Individual seasons', 'seasons', data.seasons), check('4K', 'fourK', data.fourK),
      check('Approve requests', 'approve', data.approve),
      field('Weekly limit · resets Monday UTC · −1 for unlimited', input('weekly', { type: 'number', min: -1, required: true, value: data.weekly ?? 0 })));
  const advanced = el('details', { class: 'hh-advanced' },
    el('summary', {}, 'Advanced request permissions'), permissions);
  permissions.addEventListener('invalid', () => { advanced.open = true; }, true);
  fields.append(advanced);
  page.replaceChildren(button('← Users', back), form);
  if (user) userActions(ctx, page, user, back);
  page.scrollIntoView();
}

function userList(ctx, page, snapshot, overview, back) {
  const list = el('section', { class: 'wp-card hh-users', 'data-setting-id': 'users-list' }, button('Add user', () => editor(ctx, page, null, back)));
  const summary = new Map(overview.map(row => [row.user.id, row]));
  for (const user of snapshot.users) {
    const stats = summary.get(user.id);
    const usage = snapshot.weeklyUsage?.[user.id] ?? 0;
    const limit = user.policy?.weekly;
    const detail = [user.created && 'Joined ' + date(user.created), user.policy?.kids && 'Kids', user.locked && 'PIN set', !user.hasPassword && 'Shared access only',
      usage + (limit >= 0 ? ' of ' + limit : '') + ' requests this week'];
    const title = el('div', {}, el('strong', {}, user.name),
      el('p', { class: 'muted' }, user.username, ' · ', user.role, user.id === ctx.household.activeId && ' · You'),
      el('p', { class: 'muted' }, detail.filter(Boolean).join(' · ')));
    if (stats) {
      const hours = value => Math.round((value || 0) / 36000) / 100 + ' h';
      title.append(el('p', { class: 'muted' }, [stats.reading + ' reading', stats.queued + ' queued',
        stats.finished + ' finished', hours(stats.readMs) + ' reading', hours(stats.listenMs) + ' listening',
        stats.devices + ' devices', stats.lastActive ? 'Last active ' + date(stats.lastActive) : 'Never signed in'].join(' · ')));
    }
    list.append(el('div', { class: 'hh-line' }, badge(user), title,
      button('Edit', () => editor(ctx, page, user, back))));
  }
  page.replaceChildren(list);
}

function userActions(ctx, page, user, back) {
  const group = el('section', { class: 'wp-card' }, el('h2', {}, 'Data and access'));
  const status = el('p', { role: 'status' });
  const self = user.id === ctx.household.activeId;
  const path = '/api/users/' + user.id;
  function action(title, explanation, endpoint, reload = false) {
    const go = button(title, () => {
      const confirm = button('Confirm ' + title.toLowerCase(), async () => {
        confirm.disabled = true;
        try {
          const result = await ctx.api(endpoint, { method: 'DELETE' });
          if (reload) return ctx.changed();
          await back();
          page.prepend(el('p', { role: 'status' }, result?.message || title + ' completed.'));
        } catch (error) {
          status.textContent = error.message;
          confirm.disabled = false;
        }
      });
      status.replaceChildren(el('span', {}, explanation), confirm, button('Cancel', () => status.replaceChildren()));
      confirm.focus();
    });
    group.append(go);
  }
  action('Clear viewing history', 'Clear watched titles, progress and viewing statistics for ' + user.name + '?', base + '/users/' + user.id + '/history');
  action('Reset personal data', 'Permanently clear the shelf, progress, marks, statistics and Theater data for ' + user.name + '?', path + '/data');
  action('Sign out everywhere', 'End all sessions for ' + user.username + '?', path + '/tokens', self);
  if (!self && user.id !== 1) action('Delete user', 'Permanently delete ' + user.username + ' and their data?', path);
  group.append(status);
  page.append(group);
}

function deviceList(ctx, page, snapshot, back) {
  const users = new Map(snapshot.users.map(user => [user.id, user]));
  const wrap = el('div', { 'data-setting-id': 'devices-access' });
  for (const device of snapshot.devices) {
    const owner = users.get(device.accountId);
    const active = users.get(device.activeId);
    const id = base + '/devices/' + encodeURIComponent(device.id);
    const extra = new Set(device.userIds || []);
    const selected = new Map();
    const { form, fields } = formFor(device.device || 'Device', 'Save access', async () => {
      const userIds = [...selected].filter(([, box]) => box.checked).map(([key]) => key);
      if (userIds.length && [owner, ...userIds.map(key => users.get(key))].some(user => !user?.locked && !user?.policy?.kids)) {
        throw new Error('Set a PIN in Users for every adult on this device, including the owner.');
      }
      const result = await ctx.api(id, { method: 'PUT', body: { userIds } });
      if (device.current || result.activeId !== ctx.household.activeId) return ctx.changed();
      await back();
    });
    const summary = [device.current && 'This device', 'Signed in by ' + (owner?.username || 'Unknown user'),
      active ? 'Watching as ' + active.name : 'Locked', date(device.lastSeen), (device.streams || 0) + ' streams'];
    fields.append(el('p', { class: 'muted' }, summary.filter(Boolean).join(' · ')));
    const choices = el('fieldset', {}, el('legend', {}, 'Additional users'),
      el('p', { class: 'muted' }, 'The owner always has access. Choose who else can use this device. Leave every box clear for a personal device. Shared sessions do not grant administrator access.'));
    for (const user of snapshot.users) {
      if (user.id === device.accountId) continue;
      const label = check(user.name + ' · ' + user.username, 'extraUser', extra.has(user.id));
      selected.set(user.id, label.querySelector('input'));
      choices.append(label);
    }
    fields.append(choices, el('p', { class: 'muted' }, device.current ? 'Saving access locks this device and opens the user picker.' : 'Saving access locks this device.'));
    const revoke = button('Revoke', async () => {
      if (revoke.textContent === 'Revoke') { revoke.textContent = 'Confirm sign-out'; return; }
      revoke.disabled = true;
      try {
        await ctx.api(id, { method: 'DELETE' });
        if (device.current) ctx.changed();
        else await back();
      } catch (error) { form.querySelector('[role="alert"]').textContent = error.message; revoke.disabled = false; }
    });
    form.append(revoke);
    wrap.append(form);
  }
  if (!snapshot.devices.length) wrap.append(el('p', { class: 'muted' }, 'No signed-in devices.'));
  page.append(wrap);
}


export async function renderHousehold(ctx, tab) {
  ctx.setWatchTab('settings');
  const page = el('section', { class: 'wp-page hh-page' });
  ctx.show(page);
  if (tab === 'switch') return picker(ctx, page);
  if (!ctx.household.admin) {
    page.replaceChildren(link('#/watch', '← Theater'), el('p', { role: 'alert' }, 'Administrator access required.'));
    return;
  }
  async function draw() {
    const snapshot = await ctx.api(base + '/admin');
    if (tab === 'users') {
      const summary = await ctx.api('/api/users/overview').catch(() => []);
      userList(ctx, page, snapshot, summary, draw);
      return;
    }
    page.replaceChildren();
    if (tab === 'devices') return deviceList(ctx, page, snapshot, draw);
    const history = el('section', { class: 'wp-card', 'data-setting-id': 'history-activity' }, el('h2', {}, 'Account activity'));
    for (const item of snapshot.audit) history.append(el('p', {}, date(item.time), ' · ', item.user, ' · ', item.action, ' ', item.detail));
    page.append(history);
    const audit = await ctx.api('/api/users/audit').catch(() => null);
    const logs = el('section', { class: 'wp-card' }, el('h2', {}, 'Server logs'));
    if (!audit) logs.append(el('p', {}, 'Server logs unavailable.'));
    else for (const entry of audit) {
      if (!String(entry.action).startsWith('household ')) {
        logs.append(el('p', {}, [date(entry.time), entry.user, entry.action, entry.address, entry.detail].filter(Boolean).join(' · ')));
      }
    }
    page.append(logs);
    if (ctx.acquisition === false) return;
    const decisions = el('section', { class: 'wp-card' }, el('h2', {}, 'Request decisions'));
    page.append(decisions);
    try {
      const queue = await ctx.api('/api/video/acquisition/admin');
      for (const entry of queue.decisions || []) {
        const actor = snapshot.users.find(p => p.id === entry.actor);
        decisions.append(el('p', {}, date(entry.at), ' · ', actor?.name || entry.actor, entry.approve ? ' approved ' : ' declined ', entry.id));
      }
      if (!queue.decisions?.length) decisions.append(el('p', {}, 'No decisions yet.'));
    } catch { decisions.append(el('p', {}, 'Decision history unavailable.')); }
  }
  await draw();
}
