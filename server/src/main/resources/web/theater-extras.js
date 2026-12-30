// Acquisition details and inbox. Server owns authorization and all acquisition decisions.
const BASE = '/api/video/acquisition';
const activeStates = new Set(['pending', 'approved', 'searching', 'downloading', 'processing', 'monitoring', 'external_pending', 'series_active', 'review']);
const labels = {missing:'Not in your library',pending:'Awaiting approval',approved:'Approved',searching:'Searching',downloading:'Downloading',processing:'Processing',review:'Needs review',monitoring:'Approved · Waiting for a release',external_pending:'Awaiting Seerr approval',series_active:'Series download active',ready:'Ready to watch',available:'In your library',declined:'Request declined',failed:'Request failed'};
function statusText(card) {
  return !card.playId && ['ready','available'].includes(card.status) ? 'Awaiting library scan' : labels[card.status];
}
function scopeText(card) {
  if (card.kind !== 'show' || !card.requestId) return '';
  return card.seasons?.length ? (card.seasons.length === 1 ? 'Season ' : 'Seasons ') + card.seasons.join(', ') : 'Whole series';
}
let sequence = 0;
function el(tag, attrs = {}, ...children) {
  const node = document.createElement(tag);
  for (const [key, value] of Object.entries(attrs)) {
    if (value == null || value === false) continue;
    if (key === 'class') node.className = value;
    else if (key.startsWith('on')) node.addEventListener(key.slice(2), value);
    else node.setAttribute(key, String(value));
  }
  for (const child of children.flat(Infinity)) if (child != null && child !== false) node.append(child instanceof Node ? child : document.createTextNode(String(child)));
  return node;
}
const button = (label, action, primary = false) => el('button', {type:'button',class:`tx-button${primary ? ' tx-primary' : ''}`,onclick:action}, label);
const identity = card => ({kind:card.kind === 'movie' ? 'movie' : 'show',tmdb:String(card.tmdb || card.tmdbId || '')});
const valid = card => !!identity(card).tmdb;
function canRequest(ctx, card, season = false) {
  const { kind, tmdb } = identity(card);
  if (ctx.labReady === false || (ctx.lab && (kind !== 'movie' || tmdb !== '775'))) return false;
  const permission = kind === 'movie' ? 'movies' : season ? 'seasons' : 'shows';
  return ctx.permissions?.[permission] !== false;
}
const waiting = card => activeStates.has(card.status) || !card.playId && ['ready','available'].includes(card.status);
const sandboxText = ctx => ctx.seerrPilot
  ? 'Live pilot · Send to Seerr creates a real request. A second approval in Seerr is required.'
  : ctx.lab ? 'Isolated acquisition lab · Silent test pattern only. Approve the request to transfer and index the local sample. No film or public sources are used.' : 'Sandbox preview: requests and approvals stay in a test queue. No live downloads are started.';
const api = (ctx, path, method = 'GET', body) => {
  if (path === '/requests' && method === 'POST' && !canRequest(ctx, body, !!body.seasons?.length)) throw new Error('Only the featured test title can be requested in this lab.');
  return ctx.api(BASE + path, {method, ...(body !== undefined ? {body} : {})});
};
const errorText = error => error?.message || 'Something went wrong. Please try again.';
function imageUrl(value) {
  try { const url = new URL(value, location.href); return value && url.origin === location.origin && /^https?:$/.test(url.protocol) ? url.href : null; } catch { return null; }
}
function picture(value, className, alt = '') {
  const src = imageUrl(value);
  return src ? el('img',{src,alt,class:className,loading:'lazy',decoding:'async',onerror:e=>e.currentTarget.remove()}) : null;
}
function trailerUrl(value) {
  try {
    const url = new URL(value);
    if (url.protocol !== 'https:' || url.username || url.password || url.port) return null;
    let id;
    if (['youtube.com','www.youtube.com','m.youtube.com'].includes(url.hostname)) id = url.pathname === '/watch' ? url.searchParams.get('v') : /^\/(?:embed|shorts)\/([\w-]{11})$/.exec(url.pathname)?.[1];
    else if (url.hostname === 'youtu.be') id = url.pathname.slice(1);
    return /^[\w-]{11}$/.test(id || '') ? `https://www.youtube.com/watch?v=${id}` : null;
  } catch { return null; }
}
function status(card) {
  const percent = Number(card.progress);
  const row = el('div',{class:`tx-status tx-status-${card.status || 'missing'}`,role:'status','aria-live':'polite'},el('span',{},statusText(card) || 'Status unavailable'));
  if (activeStates.has(card.status) && percent >= 0) row.append(el('progress',{max:100,value:Math.min(100,percent),'aria-label':'Acquisition progress'}),el('span',{},`${Math.min(100,Math.round(percent))}%`));
  return row;
}
function play(card) {
  return card.playId && ['ready','available'].includes(card.status) ? el('a',{class:'tx-button tx-primary',href:`#/watch/${card.kind === 'show' ? 'item' : 'play'}/${encodeURIComponent(card.playId)}`},card.kind === 'show' ? 'Browse episodes' : 'Play') : null;
}
async function busy(node, message, operation) {
  node.disabled = true;
  try { await operation(); } catch (error) { message.textContent = errorText(error); } finally { node.disabled = false; }
}
export async function quickRequest(ctx, source, onChange = () => {}) {
  if (!canRequest(ctx, source)) throw new Error(ctx.lab ? 'Only the featured test title can be requested in this lab.' : 'This profile cannot request this title.');
  if (!valid(source)) throw new Error('This title has no catalog identifier.');
  const card = await api(ctx,'/requests','POST',{...identity(source),seasons:[]});
  onChange(card);
  return card;
}
export function openTitle(ctx, source, onChange = () => {}) {
  const previous = document.activeElement;
  const id = `tx-title-${++sequence}`;
  const dialog = el('dialog',{class:'tx-dialog','aria-labelledby':id});
  const content = el('div',{class:'tx-content'});
  const message = el('p',{class:'tx-message',role:'status','aria-live':'polite'});
  const closeButton = button('Close',()=>dialog.close()); closeButton.classList.add('tx-close'); closeButton.setAttribute('aria-label','Close title details');
  dialog.append(closeButton,content,message); document.body.append(dialog);
  let card = {...source}, details = null, alive = true, timer, loading = false, mutating = false, revision = 0;
  function close() { if (dialog.open) dialog.close(); else cleanup(); }
  let releaseCleanup;
  function cleanup() { if (!alive) return; alive = false; clearTimeout(timer); releaseCleanup?.(); dialog.remove(); if (previous?.isConnected) previous.focus(); }
  dialog.addEventListener('close',cleanup,{once:true});
  dialog.addEventListener('click',event=> { if (event.target === dialog) { const rect=dialog.getBoundingClientRect(); if(event.clientX<rect.left || event.clientX>rect.right || event.clientY<rect.top || event.clientY>rect.bottom) close(); } });
  function update(updated) { if (!alive) return; card = {...card,...updated}; onChange(card); if(!mutating) render(); }
  async function mutate(node, operation) { if (mutating) return; mutating=true; revision++; message.textContent=''; await busy(node,message,async()=>update(await operation())); mutating=false; render(); }
  function render() {
    if (!alive) return;
    const focused = content.contains(document.activeElement) ? document.activeElement : null;
    const focusKey = focused?.dataset.txAction;
    const focusLabel = focused?.getAttribute('aria-label') || focused?.textContent;
    const meta = [card.year,scopeText(card),card.rating,Number(card.score)>0 ? `★ ${Number(card.score).toFixed(1)} / 10` : null, details?.runtime > 0 ? `${details.runtime} min` : null,card.kind === 'show' ? 'TV series' : 'Movie'].filter(Boolean);
    const hero = el('header',{class:'tx-hero'},picture(card.backdrop || card.poster,'tx-backdrop'),el('div',{class:'tx-hero-copy'},el('p',{class:'tx-eyebrow'},'UNISON THEATER · TITLE DETAILS'),el('h2',{id,tabindex:-1},card.title || 'Untitled'),el('p',{class:'tx-meta'},meta.join(' · ')),el('p',{class:'tx-genres'},(card.genres || []).join(' · '))));
    const actions = el('div',{class:'tx-actions'});
    const playback = play(card); if (playback) actions.append(playback);
    const quality = el('input', { type: 'checkbox' });
    if (!playback && card.status === 'missing' && ctx.permissions?.fourK && (canRequest(ctx, card) || card.kind === 'show' && canRequest(ctx, card, true))) {
      actions.append(el('label', { class: 'hh-check' }, quality, 'Request in 4K'));
    }
    const qualityChoice = () => quality.checked && ctx.permissions?.fourK ? { fourK: true } : {};
    if (!playback && card.status === 'missing' && canRequest(ctx, card)) {
      const request = button(card.kind === 'show' ? 'Request whole series' : 'Request movie',()=>mutate(request,()=> { if (!canRequest(ctx, card)) throw new Error('This title cannot be requested in this lab.'); return api(ctx,'/requests','POST',{...identity(card),...qualityChoice(),seasons:[]}); }),true);
      request.disabled=!valid(card) || mutating; actions.append(request);
    }
    const save = button(card.saved ? '✓ In My List' : '+ My List',()=>mutate(save,()=>api(ctx,'/interest','PUT',{...identity(card),saved:!card.saved})));
    save.dataset.txAction = 'save';
    save.setAttribute('aria-pressed',String(!!card.saved)); save.disabled=!valid(card) || mutating;
    const follow = button(card.following ? 'Following' : card.kind === 'show' ? 'Follow new episodes' : 'Follow release',()=>mutate(follow,()=>api(ctx,'/interest','PUT',{...identity(card),following:!card.following})));
    follow.dataset.txAction = 'follow';
    follow.setAttribute('aria-pressed',String(!!card.following)); follow.disabled=!valid(card) || mutating;
    actions.append(save,follow);
    const trailer=trailerUrl(details?.trailer); if(trailer) actions.append(el('a',{class:'tx-button',href:trailer,target:'_blank',rel:'noopener noreferrer'},'Watch trailer ↗'));
    const body=el('div',{class:'tx-body'},actions,status(card),el('p',{class:'tx-sandbox'},sandboxText(ctx)),el('p',{class:'tx-overview'},card.overview || 'No synopsis available.'));
    if (!details) body.append(el('p',{class:'tx-muted'},'Loading cast, crew and seasons…'));
    if (details?.release) body.append(el('p',{class:'tx-muted'},`Release: ${details.release}`));
    if (details?.directors?.length) body.append(el('p',{class:'tx-muted'},`Directed by ${details.directors.join(', ')}`));
    if (details?.cast?.length) body.append(el('section',{},el('h3',{},'Cast'),el('div',{class:'tx-cast'},details.cast.map(person=>el('div',{class:'tx-person'},picture(person.photo,'tx-headshot'),el('strong',{},person.name),el('span',{},person.role || ''))))));
    if(card.kind==='show' && details?.seasons?.length) body.append(el('section',{},el('h3',{},'Seasons'),el('div',{class:'tx-seasons'},details.seasons.map(season=> {
      const row=el('div',{class:'tx-season'},el('div',{},el('strong',{},season.number === 0 ? 'Specials' : `Season ${season.number}`),el('span',{},[season.year,`${season.episodeCount || 0} episodes`].filter(Boolean).join(' · '))));
      if(season.owned) row.append(el('span',{class:'tx-pill'},'In library'));
      else if(season.requested) row.append(el('span',{class:'tx-pill'},'Requested'));
      else if (canRequest(ctx, card, true)) { const request=button('Request season',()=>mutate(request,async()=> { const result=await api(ctx,'/requests','POST',{...identity(card),...qualityChoice(),seasons:[season.number]}); season.requested=true; return result; })); request.disabled=mutating; request.setAttribute('aria-label',`Request season ${season.number}`); row.append(request); }
      return row;
    }))));
    if(details?.similar?.length) body.append(el('section',{},el('h3',{},'More like this'),el('div',{class:'tx-similar'},details.similar.map(item=>{ const b=button('',()=> { close(); openTitle(ctx,item,onChange); }); b.classList.add('tx-similar-title'); const poster=picture(item.poster,'tx-poster'); if(poster) b.append(poster); b.append(el('span',{},item.title)); return b; }))));
    content.replaceChildren(hero,body);
    if (focusLabel) [...content.querySelectorAll('button,a')].find(node => focusKey ? node.dataset.txAction === focusKey : (node.getAttribute('aria-label') || node.textContent) === focusLabel)?.focus({preventScroll:true});
  }
  async function refresh() {
    if (!alive || loading || mutating) { if(alive) timer=setTimeout(refresh,5000); return; }
    loading=true; const requestRevision = revision;
    try { if(!valid(card)) throw new Error('This title has no catalog identifier.'); const result=await api(ctx,`/details/${identity(card).kind}/${encodeURIComponent(identity(card).tmdb)}`); if(alive && requestRevision === revision && !mutating) { details=result; const next={...card,...result.card}; const changed=JSON.stringify(next)!==JSON.stringify(card); card=next; render(); if(changed) onChange(card); } }
    catch(error) { if(alive) message.textContent=errorText(error); }
    finally { loading=false; if(alive) timer=setTimeout(refresh,waiting(card) ? 4000 : 15000); }
  }
  render(); dialog.showModal(); releaseCleanup = ctx.onLeave(close); closeButton.focus(); refresh();
  return {close};
}
export function followButton(ctx, source) {
  let card={...source,kind:'show'};
  const control=button(card.following ? 'Following' : 'Follow new episodes',async()=> {
    control.disabled=true;
    try { card={...card,...await api(ctx,'/interest','PUT',{...identity(card),following:!card.following})}; render(); }
    catch(error) { control.textContent='Try following again'; control.title=errorText(error); }
    finally { control.disabled=!valid(card); }
  });
  function render() { control.textContent=card.following ? 'Following' : 'Follow new episodes'; control.setAttribute('aria-pressed',String(!!card.following)); control.disabled=!valid(card); }
  render();
  if(valid(card) && source.following == null) api(ctx,`/details/show/${encodeURIComponent(identity(card).tmdb)}`).then(result=>{card={...card,...result.card};render();}).catch(()=>{});
  return control;
}
export function mountInbox(ctx, element, activity, onChange = () => {}) {
  let alive=true,timer,loading=false,data=activity || {},queue=[],pending=new Set();
  const root=el('div',{class:'tx-inbox'}),message=el('p',{class:'tx-message',role:'status','aria-live':'polite'}),sections=el('div');
  root.append(el('p',{class:'tx-sandbox'},sandboxText(ctx)),message,sections); element.append(root);
  function cardRow(card) { const detail=button(card.title || 'Untitled',()=>openTitle(ctx,card,changed=>{onChange(changed);refresh();})); detail.classList.add('tx-text-button'); return el('div',{class:'tx-inbox-title'},picture(card.poster,'tx-small-poster'),el('div',{},detail,el('span',{class:'tx-muted'},[card.year,scopeText(card),statusText(card)].filter(Boolean).join(' · ')))); }
  function render() {
    if(!alive) return; const groups=[];
    const limits = data.permissions;
    if (limits) {
      const types = [['movies', 'movies'], ['shows', 'series'], ['seasons', 'seasons'], ['fourK', '4K']]
        .filter(([key]) => limits[key]).map(([, name]) => name);
      groups.push(el('section', {}, el('h2', {}, 'My request allowance'),
        el('p', {}, types.join(' · ') || 'Requests disabled'),
        el('p', { class: 'tx-muted' }, limits.weekly < 0 ? 'Unlimited weekly requests' :
          `${limits.used} of ${limits.weekly} requests used this week`)));
    }
    const notes=el('section',{},el('h2',{},'Notifications'));
    if(!data.notifications?.length) notes.append(el('p',{class:'tx-muted'},'You’re all caught up.'));
    for(const note of data.notifications || []) { const row=el('div',{class:`tx-inbox-row${note.read ? '' : ' tx-unread'}`},el('div',{},el('p',{},note.text),note.card ? cardRow(note.card) : null)); if(!note.read) { const read=button('Mark read',()=>run(`note:${note.id}`,read,async()=>{await api(ctx,`/notifications/${encodeURIComponent(note.id)}`,'PUT',{});note.read=true;render();}));read.disabled=pending.has(`note:${note.id}`);row.append(read); } notes.append(row); } groups.push(notes);
    const followed=el('section',{},el('h2',{},'Following'));
    if(!data.following?.length) followed.append(el('p',{class:'tx-muted'},'Follow releases and new episodes from a title’s details.'));
    for(const card of data.following || []) { const unfollow=button('Unfollow',()=>run(`follow:${card.kind}:${card.tmdb}`,unfollow,async()=>{const changed=await api(ctx,'/interest','PUT',{...identity(card),following:false});onChange(changed);data.following=data.following.filter(item=>item !== card);render();}));unfollow.disabled=pending.has(`follow:${card.kind}:${card.tmdb}`);followed.append(el('div',{class:'tx-inbox-row'},cardRow(card),unfollow)); } groups.push(followed);
    if(data.admin) { const admin=el('section',{},el('h2',{},'Approval queue'),el('p',{class:'tx-muted'},ctx.seerrPilot ? 'Only the selected pilot request can be sent.' : ctx.lab ? 'Local demo requests awaiting an administrator’s decision.' : 'Sandbox requests awaiting an administrator’s decision.'));
      if(!queue.length) admin.append(el('p',{class:'tx-muted'},'No requests need approval.'));
      for(const item of queue) { const actions=el('div',{class:'tx-actions'}); for(const approve of [true,false]) { const action=button(approve ? (data.seerrPilot ? 'Send to Seerr' : 'Approve') : 'Decline',()=>run(`admin:${item.id}`,action,async()=>{const result=await api(ctx,`/admin/${encodeURIComponent(item.id)}`,'POST',{approve,sendToSeerr:approve && data.seerrPilot === true});
        if (result.status === 'review') message.textContent='Check Seerr before taking further action. No automatic retry.';
        queue=queue.filter(entry=>entry.id!==item.id);render();}),approve);action.disabled=pending.has(`admin:${item.id}`);actions.append(action); } admin.append(el('div',{class:'tx-inbox-row'},el('div',{},cardRow(item.card),item.card.fourK ? el('strong',{},'4K') : null,el('p',{class:'tx-muted'},`Requested by ${(item.requesters || []).join(', ') || 'a member'}${item.created ? ` · ${new Date(item.created).toLocaleDateString()}` : ''}`)),actions)); } groups.push(admin); }
    sections.replaceChildren(...groups);
  }
  async function run(key,node,operation) { if(pending.has(key))return;pending.add(key);message.textContent='';await busy(node,message,operation);pending.delete(key);if(alive)render(); }
  async function refresh() { if(!alive || loading)return;loading=true;clearTimeout(timer);try { const next=await api(ctx,'/activity');const admin=next.admin ? await api(ctx,'/admin') : {items:[]};if(alive){ctx.lab=next.lab === true;ctx.seerrPilot=next.seerrPilot === true;ctx.permissions=next.permissions;ctx.labReady=true;data=next;queue=admin.items || [];root.querySelector('.tx-sandbox').textContent=sandboxText(ctx);render();} } catch(error){if(alive)message.textContent=errorText(error);}finally{loading=false;if(alive)timer=setTimeout(refresh,ctx.lab ? 5000 : 15000);} }
  render();refresh();
  return ()=> {alive=false;clearTimeout(timer);root.remove();};
}
