function node(tag, attrs = {}, ...children) {
  const out = document.createElement(tag);
  for (const [key, value] of Object.entries(attrs)) {
    if (value === undefined || value === null || value === false) continue;
    if (key === 'class') out.className = value;
    else if (key === 'checked' || key === 'disabled') out[key] = !!value;
    else if (key.startsWith('on')) out.addEventListener(key.slice(2), value);
    else out.setAttribute(key, value === true ? '' : String(value));
  }
  for (const child of children.flat()) if (child !== null && child !== undefined) out.append(child instanceof Node ? child : document.createTextNode(String(child)));
  return out;
}

function fieldRow(title, description, control) {
  return node('div', { class: 'wp-row' }, node('div', { class: 'wp-row-copy' }, node('h3', {}, title), node('p', {}, description)), control);
}

function toggle(label, checked, name) {
  const input = node('input', { type: 'checkbox', name, checked, 'aria-label': label });
  return { input, element: node('label', { class: 'wp-switch' }, input, node('span', { class: 'wp-switch-track', 'aria-hidden': 'true' }), node('span', { class: 'wp-switch-label' }, label)) };
}

export async function renderProfile(ctx) {
  ctx.setWatchTab('profile');
  if (!ctx.embedded) ctx.show(node('p', { class: 'muted' }, 'Loading viewing preferences…'));
  let profile;
  try { profile = await ctx.api('/api/video/profile'); }
  catch (error) {
    if (ctx.embedded) throw error;
    ctx.show(node('section', { class: 'v-page wp-page' }, node('a', { class: 'wp-back', href: '#/watch' }, '← Back to Theater'), node('h1', {}, 'Viewing preferences'), node('p', { class: 'wp-error', role: 'alert' }, error?.message || 'Could not load viewing preferences.')));
    return;
  }

  const page = node('div', { class: 'v-page wp-page' });
  const status = node('p', { class: 'wp-status', role: 'status', 'aria-live': 'polite' });
  const save = node('button', { class: 'btn primary wp-save', type: 'submit' }, 'Save preferences');
  const language = node('input', { class: 'wp-input wp-language', name: 'subtitleLanguage', value: profile.subtitleLanguage || '', maxlength: '2', pattern: '[A-Za-z]{2}', placeholder: 'Any language', 'aria-label': 'Preferred subtitle language (two-letter code)' });
  const mode = node('select', { class: 'wp-input', name: 'subtitleMode', 'aria-label': 'Default subtitle mode' },
    node('option', { value: 'off', selected: profile.subtitleMode === 'off' }, 'Off'),
    node('option', { value: 'sidecar', selected: profile.subtitleMode === 'sidecar' }, 'Sidecar subtitles'),
    node('option', { value: 'text', selected: profile.subtitleMode === 'text' }, 'Sidecar, then embedded text'));
  const genreBox = node('div', { class: 'wp-genres', role: 'group', 'aria-label': 'Favorite genres, up to five' });
  const selected = new Set(profile.favoriteGenres || []);
  (profile.genres || []).forEach((genre, index) => {
    const input = node('input', { type: 'checkbox', name: 'favoriteGenres', value: genre, checked: selected.has(genre), id: `wp-genre-${index}` });
    const chip = node('label', { class: `wp-chip${selected.has(genre) ? ' on' : ''}`, for: input.id }, input, node('span', {}, genre));
    input.addEventListener('change', () => {
      const overLimit = input.checked && genreBox.querySelectorAll('input:checked').length > 5;
      if (overLimit) input.checked = false;
      chip.classList.toggle('on', input.checked);
      genreHint.textContent = overLimit ? 'Choose up to five genres.' : `${genreBox.querySelectorAll('input:checked').length} of 5 selected`;
    });
    genreBox.append(chip);
  });
  const genreHint = node('p', { class: 'wp-hint' }, `${genreBox.querySelectorAll('input:checked').length} of 5 selected`);
  const blur = toggle('Blur spoilers', !!profile.spoilerBlur, 'spoilerBlur');
  const skip = toggle('Skip labeled intros', !!profile.autoSkipIntro, 'autoSkipIntro');
  const next = toggle('Play next episode automatically', !!profile.autoNextEpisode, 'autoNextEpisode');
  const hide = toggle('Hide watched titles', !!profile.hideWatched, 'hideWatched');
  const defaults = { audioLanguage: profile.audioLanguage || '', quality: profile.quality || 'original', subtitleFont: profile.subtitleFont || 'sans', subtitleSize: Number(profile.subtitleSize) || 100, subtitleColor: profile.subtitleColor || 'white', subtitleBackground: profile.subtitleBackground || 'shadow', subtitlePosition: profile.subtitlePosition || 'bottom', countdownSeconds: Number(profile.countdownSeconds ?? 8), stillWatchingAfter: Number(profile.stillWatchingAfter ?? 0), autoSkipRecap: !!profile.autoSkipRecap };
  const select = (name, value, options, label) => node('select', { class: 'wp-input', name, 'aria-label': label }, options.map(([v, t]) => node('option', { value: v, selected: String(value) === v }, t)));
  const audioLanguage = node('input', { class: 'wp-input wp-language', name: 'audioLanguage', value: defaults.audioLanguage, maxlength: '2', pattern: '[A-Za-z]{2}', placeholder: 'Original audio', 'aria-label': 'Preferred audio language' });
  const quality = select('quality', defaults.quality, [['original','Original'],['adaptive','Adaptive'],['1080p','1080p'],['720p','720p'],['480p','480p']], 'Playback quality');
  const hdrMode = select('hdrMode', profile.hdrMode || 'auto', [['auto','Automatic'],['sdr','SDR only']], 'Dynamic range');
  const discoverDefault = select('discoverDefault', profile.discoverDefault || 'trending',
    [['trending','Trending'],['popular','Popular'],['upcoming','Upcoming'],['personal','Personal']], 'Discover starting row');
  const captionFont = select('subtitleFont', defaults.subtitleFont, [['sans','Sans serif'],['serif','Serif'],['mono','Monospace']], 'Caption font');
  const captionSize = node('input', { class: 'wp-input', type: 'range', min: '75', max: '175', step: '5', value: defaults.subtitleSize, 'aria-label': 'Caption size' });
  const sizeValue = node('output', { class: 'wp-range-value' }, `${defaults.subtitleSize}%`);
  const captionColor = select('subtitleColor', defaults.subtitleColor, [['white','White'],['yellow','Yellow'],['cyan','Cyan']], 'Caption color');
  const captionBackground = select('subtitleBackground', defaults.subtitleBackground, [['none','None'],['shadow','Soft shadow'],['black','Black panel']], 'Caption background');
  const captionPosition = select('subtitlePosition', defaults.subtitlePosition, [['bottom','Bottom'],['middle','Middle'],['top','Top']], 'Caption position');
  const captionStage = node('div', { class: 'wp-caption-stage' }, node('span', { class: 'wp-caption-sample' }, 'A caption preview appears like this.'));
  const updateCaption = () => { const sample = captionStage.firstElementChild; captionStage.className = `wp-caption-stage pos-${captionPosition.value}`; sample.className = `wp-caption-sample font-${captionFont.value} color-${captionColor.value} bg-${captionBackground.value}`; sample.style.fontSize = `${captionSize.value}%`; sizeValue.textContent = `${captionSize.value}%`; };
  [captionFont, captionColor, captionBackground, captionPosition].forEach(x => x.addEventListener('change', updateCaption)); captionSize.addEventListener('input', updateCaption); updateCaption();
  const countdown = node('input', { class: 'wp-input', type: 'number', min: '3', max: '30', value: defaults.countdownSeconds, 'aria-label': 'Next episode countdown seconds' });
  const stillWatching = select('stillWatchingAfter', defaults.stillWatchingAfter, [['0','Off'],['2','2 episodes'],['3','3 episodes'],['4','4 episodes'],['5','5 episodes'],['6','6 episodes']], 'Still watching prompt');
  const recap = toggle('Skip recap automatically', defaults.autoSkipRecap, 'autoSkipRecap');
  const rowKeys = ['continue','next','list','picks','recent','series','collections','genres'];
  const rowNames = { continue:'Continue watching', next:'Up next', list:'My list', picks:'Picks for you', recent:'Recently added', series:'Series', collections:'Collections', genres:'Browse by genre' };
  let homeRows = Array.isArray(profile.homeRows) && profile.homeRows.length ? profile.homeRows.filter(key => rowKeys.includes(key)) : [...rowKeys];
  const homeList = node('div', { class: 'wp-home-list' });
  const drawRows = () => { homeList.replaceChildren(); [...homeRows, ...rowKeys.filter(key => !homeRows.includes(key))].forEach(key => { const on = homeRows.includes(key), check = node('input', { type: 'checkbox', checked: on, disabled: on && homeRows.length === 1, 'aria-label': `Show ${rowNames[key]}` }); check.addEventListener('change', () => { if (check.checked) homeRows.push(key); else homeRows = homeRows.filter(x => x !== key); drawRows(); }); const index = homeRows.indexOf(key); const row = node('div', { class: `wp-home-row${on ? '' : ' muted'}` }, check, node('span', {}, rowNames[key])); if (on) { const actions = node('div', { class: 'wp-order-actions' }); for (const [delta, glyph] of [[-1,'↑'],[1,'↓']]) { const b = node('button', { type: 'button', class: 'wp-order-btn', disabled: index + delta < 0 || index + delta >= homeRows.length, 'aria-label': `Move ${rowNames[key]} ${delta < 0 ? 'up' : 'down'}` }, glyph); b.addEventListener('click', () => { const nextIndex = homeRows.indexOf(key) + delta; [homeRows[nextIndex], homeRows[nextIndex - delta]] = [homeRows[nextIndex - delta], homeRows[nextIndex]]; drawRows(); }); actions.append(b); } row.append(actions); } else row.append(node('span', { class: 'wp-off-label' }, 'Off')); homeList.append(row); }); };
  drawRows();
  const resetRows = node('button', { type: 'button', class: 'wp-reset' }, 'Reset order and rows'); resetRows.addEventListener('click', () => { homeRows = [...rowKeys]; drawRows(); });
  const form = node('form', { class: 'wp-form' });
  function card(title, ...rows) {
    return node('section', { class: 'wp-card' }, node('div', { class: 'wp-card-heading' }, node('h2', {}, title)), ...rows);
  }
  const groups = [
    ['Playback',
      card('Video & audio',
        fieldRow('Playback quality', 'Choose the starting quality for each title.', quality),
        fieldRow('Dynamic range', 'Use HDR on supported displays or prefer SDR.', hdrMode),
        fieldRow('Audio language', 'Enter a two-letter code such as en, or leave blank for original audio.', audioLanguage)),
      card('Episodes',
        fieldRow('Autoplay', 'Continue to the next episode when available.', next.element),
        fieldRow('Next episode countdown', 'Seconds before the next episode starts (3–30).', countdown),
        fieldRow('Still watching prompt', 'Ask whether to continue after this many episodes.', stillWatching),
        fieldRow('Intro skipping', 'Skip intros marked by chapter data.', skip.element),
        fieldRow('Recap skipping', 'Skip recap chapters when playback begins.', recap.element))],
    ['Subtitles',
      card('Subtitle defaults',
        fieldRow('Default subtitles', 'Sidecars are local SRT or VTT files. Choose embedded fallback to use other text tracks when no sidecar is available.', mode),
        fieldRow('Subtitle language', 'Use en for English or fr for French. Leave blank for any language.', language)),
      card('Caption appearance',
        node('div', { class: 'wp-caption-preview', 'aria-label': 'Live caption sample' }, captionStage),
        fieldRow('Font', 'Choose a typeface for captions.', captionFont),
        fieldRow('Size', 'Scale captions from 75% to 175%.', node('div', { class: 'wp-range' }, captionSize, sizeValue)),
        fieldRow('Color', 'Choose the caption text color.', captionColor),
        fieldRow('Background', 'Set a background for readability.', captionBackground),
        fieldRow('Position', 'Choose where captions appear.', captionPosition))],
    ['Home & Discover',
      card('Browsing',
        fieldRow('Open Discover on', 'Choose your starting row.', discoverDefault),
        fieldRow('Spoiler blur', 'Hide spoiler artwork and details until you reveal them.', blur.element),
        fieldRow('Watched titles', 'Remove watched titles from suggestions.', hide.element),
        fieldRow('Favorite genres', 'Pick up to five genres to tune suggestions.', node('div', { class: 'wp-genre-wrap' }, genreBox, genreHint))),
      card('Home rows', node('div', { class: 'wp-home-list-wrap' }, homeList, resetRows))],
  ];
  const panels = groups.map(([label, ...cards], index) =>
    node('div', { class: 'wp-panel', id: 'wp-panel-' + index, role: 'region', 'aria-label': label }, cards));
  function selectGroup(index, reveal = true, focusTarget = null) {
    panels.forEach((panel, i) => {
      panel.hidden = index !== i;
      buttons[i].setAttribute('aria-pressed', String(index === i));
    });
    if (reveal && ctx.revealPreference) {
      return ctx.revealPreference(index, focusTarget);
    }
    if (focusTarget) focusTarget.focus?.();
  }
  const buttons = groups.map(([label], index) => node('button', {
    type: 'button', 'aria-controls': panels[index].id, onclick: () => selectGroup(index),
  }, label));
  selectGroup(0, false);
  if (!ctx.embedded) form.append(node('div', { class: 'wp-categories', role: 'group', 'aria-label': 'Viewing settings' }, buttons));
  form.append(...panels, node('div', { class: 'wp-actions' }, status, save));
  // All sections share one save. Reveal a failing field before the browser focuses it.
  form.addEventListener('invalid', event => {
    const index = panels.findIndex(panel => panel.contains(event.target));
    if (index >= 0) selectGroup(index, true, event.target);
  }, true);
  form.addEventListener('input', () => { status.textContent = ''; });
  form.addEventListener('submit', async event => {
    event.preventDefault();
    status.className = 'wp-status'; status.textContent = 'Saving…'; save.disabled = true;
    const code = language.value.trim().toLowerCase();
    if (code && !/^[a-z]{2}$/.test(code)) { status.className = 'wp-status error'; status.textContent = 'Enter a two-letter language code, or leave it blank.'; save.disabled = false; await selectGroup(1, true, language); return; }
    const audioCode = audioLanguage.value.trim().toLowerCase();
    if (audioCode && !/^[a-z]{2}$/.test(audioCode)) { status.className = 'wp-status error'; status.textContent = 'Enter a two-letter audio language code, or leave it blank.'; save.disabled = false; await selectGroup(0, true, audioLanguage); return; }
    if (!Number.isInteger(Number(countdown.value)) || Number(countdown.value) < 3 || Number(countdown.value) > 30) { status.className = 'wp-status error'; status.textContent = 'Countdown must be between 3 and 30 seconds.'; save.disabled = false; await selectGroup(0, true, countdown); return; }
    const body = { subtitleMode: mode.value, subtitleLanguage: code, spoilerBlur: blur.input.checked, autoSkipIntro: skip.input.checked, autoNextEpisode: next.input.checked, hideWatched: hide.input.checked, favoriteGenres: [...genreBox.querySelectorAll('input:checked')].map(input => input.value).slice(0, 5), homeRows, hdrMode: hdrMode.value, discoverDefault: discoverDefault.value, audioLanguage: audioCode, quality: quality.value, subtitleFont: captionFont.value, subtitleSize: Number(captionSize.value), subtitleColor: captionColor.value, subtitleBackground: captionBackground.value, subtitlePosition: captionPosition.value, countdownSeconds: Number(countdown.value), stillWatchingAfter: Number(stillWatching.value), autoSkipRecap: recap.input.checked };
    try {
      profile = await ctx.api('/api/video/profile', { method: 'PUT', body });
      delete ctx.discoverFilters.row;
      status.className = 'wp-status success'; status.textContent = 'Preferences saved.';
    } catch (error) { status.className = 'wp-status error'; status.textContent = error?.message || 'Could not save preferences. Try again.'; }
    finally { save.disabled = false; }
  });
  if (ctx.embedded) return { form, select: index => selectGroup(index, false) };
  page.append(node('a', { class: 'wp-back', href: '#/watch' }, '← Theater'),
    node('header', { class: 'wp-settings-heading' }, node('h1', {}, 'Viewing settings'),
      node('p', {}, 'Changes apply to ' + (profile.profileName || 'this profile') + ' on all devices.')), form);
  ctx.show(page);
}
