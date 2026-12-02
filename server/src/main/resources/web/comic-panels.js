/* Unison web client: the rules of panel-by-panel reading, with no page and no DOM in them (the phone has the same in Kotlin).
   A stop is one rectangle the reader is shown: { page, index, rect: [x, y, w, h] } with the rectangle as fractions of its
   page; `index` is its place in the server's `panels` list of that page (-1: the whole page, inside a spread). */

// What `step` answers when the move leaves the scene: the page turns.
export const TURN = 'turn';

const lookup = (pageData, p) => (typeof pageData === 'function' ? pageData(p) : pageData instanceof Map ? pageData.get(p) : pageData?.[p]);
const sound = r => Array.isArray(r) && r.length === 4 && r.every(v => typeof v === 'number' && Number.isFinite(v))
  && r[0] >= 0 && r[1] >= 0 && r[2] > 0 && r[3] > 0 && r[0] + r[2] <= 1 + 1e-6 && r[1] + r[3] <= 1 + 1e-6;
const permutation = (list, n) => Array.isArray(list) && list.length === n && new Set(list).size === n && list.every(i => Number.isInteger(i) && i >= 0 && i < n);

// The rectangles of one page in reading order, as stops.
function pageStops(page, rtl, entry) {
  if (!entry || entry.state !== 'ready' || !Array.isArray(entry.panels)) return [];
  const n = entry.panels.length;
  const order = rtl && permutation(entry.rtl, n) ? entry.rtl : entry.panels.map((_, i) => i);
  return order.filter(i => sound(entry.panels[i])).map(i => ({ page, index: i, rect: entry.panels[i].slice() }));
}

// The stops of a scene: its pages in reading order (the anchor first). None of its pages has rectangles: none (the scene is
// whole and steps as a page). A spread where only one page has them: the other page is one stop, the whole page.
export function stops(scenePages, rtl, pageData) {
  const per = scenePages.map(p => pageStops(p, !!rtl, lookup(pageData, p)));
  if (per.every(s => !s.length)) return [];
  return per.flatMap((s, i) => (s.length ? s : [{ page: scenePages[i], index: -1, rect: [0, 0, 1, 1] }]));
}

// A step of `dir` (+1 or -1) from stop `at` of `count`: the new position, or TURN when it leaves the scene (also when `at` is -1, whole).
export function step(count, at, dir) {
  return at >= 0 && at < count && at + dir >= 0 && at + dir < count ? at + dir : TURN;
}

// Where a scene opens: -1 (whole) with no stops or the mode off; a remembered stop that is in the list; else the first stop
// going forward, the last going back. `list` is the scene's stops; `remembered` is { page, index } or null.
export function arrive(list, modeOn, dir, remembered) {
  const count = list.length;
  if (!count || !modeOn) return -1;
  const at = remembered ? findStop(list, remembered.page, remembered.index) : -1;
  if (at >= 0) return at;
  return dir >= 0 ? 0 : count - 1;
}

// The position of the stop (page, index) in the list, or -1.
export function findStop(list, page, index) {
  return list.findIndex(s => s.page === page && s.index === index);
}

// The stop for a point on a page (fractions of that page): the smallest rectangle that holds it, else the nearest by distance.
// Only that page's stops count when it has any. Returns a position in the list, or -1 for an empty list.
export function nearest(list, page, fx, fy) {
  const own = list.map((s, i) => [s, i]).filter(([s]) => s.page === page);
  const pool = own.length ? own : list.map((s, i) => [s, i]);
  let best = -1, bestKey = null;
  for (const [s, i] of pool) {
    const [x, y, w, h] = s.rect;
    const dx = Math.max(x - fx, 0, fx - (x + w)), dy = Math.max(y - fy, 0, fy - (y + h));
    const key = [Math.hypot(dx, dy), w * h];
    if (!bestKey || key[0] < bestKey[0] - 1e-12 || (Math.abs(key[0] - bestKey[0]) <= 1e-12 && key[1] < bestKey[1])) { best = i; bestKey = key; }
  }
  return best;
}

// The pan and zoom that show `rect` (x, y, w, h in the pixels of the whole-page layout) in `view` (w, h): centred, as large
// as fits inside the view less a margin of 4 percent of its shorter side, never more than `cap` times the whole fit.
// The picture is drawn with transform: translate(tx, ty) scale(scale), origin at its top left.
export function fit(rect, view, margin = 0.04, cap = 8) {
  const m = margin * Math.min(view.w, view.h);
  const aw = Math.max(view.w - 2 * m, 1), ah = Math.max(view.h - 2 * m, 1);
  const scale = Math.min(aw / rect.w, ah / rect.h, cap);
  return { scale, tx: view.w / 2 - scale * (rect.x + rect.w / 2), ty: view.h / 2 - scale * (rect.y + rect.h / 2) };
}
