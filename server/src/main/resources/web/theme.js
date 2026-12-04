// Applies the chosen look before the first paint, so a dark page or theme never flashes.
try {
  const t = localStorage.getItem('unison.theme');
  if (t === 'light' || t === 'dark') document.documentElement.dataset.theme = t;
  const s = localStorage.getItem('unison.style');
  if (s && ['default', 'stage', 'index', 'deck', 'kinetic', 'atmos', 'lounge'].includes(s) && s !== 'default') {
    document.documentElement.dataset.style = s;
  }
} catch (e) {}
