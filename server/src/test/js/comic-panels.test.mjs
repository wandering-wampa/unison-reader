// Run with: node --test server/src/test/js
import test from 'node:test';
import assert from 'node:assert/strict';
import { stops, step, arrive, findStop, nearest, fit, TURN } from '../../main/resources/web/comic-panels.js';

const ready = (panels, rtl) => ({ state: 'ready', panels, rtl });
const data = {
  1: ready([[0, 0, .5, .5], [.5, 0, .5, .5], [0, .5, 1, .5]], [1, 0, 2]),
  2: ready([[0, 0, 1, .4], [0, .4, 1, .6]]),
  3: { state: 'none', panels: [], rtl: [] },
  4: { state: 'pending', panels: [], rtl: [] },
  5: ready([[0, 0, .5, 1], [.5, 0, .5, 1]], [1, 0]),
};
const ids = l => l.map(s => `${s.page}:${s.index}`);

test('one page, both directions', () => {
  assert.deepEqual(ids(stops([1], false, data)), ['1:0', '1:1', '1:2']);
  assert.deepEqual(ids(stops([1], true, data)), ['1:1', '1:0', '1:2']);
});
test('pages with none, pending or unknown have no stops', () => {
  for (const p of [3, 4, 9]) assert.deepEqual(stops([p], false, data), []);
  assert.deepEqual(stops([3, 4], false, data), []);
  assert.deepEqual(stops([0], false, null), []);
});
test('a spread with one page lacking panels gets the whole-page stop, in reading order', () => {
  const a = stops([1, 3], false, data);
  assert.deepEqual(ids(a), ['1:0', '1:1', '1:2', '3:-1']);
  assert.deepEqual(a.at(-1).rect, [0, 0, 1, 1]);
  assert.deepEqual(ids(stops([4, 2], false, data)), ['4:-1', '2:0', '2:1']);
  assert.deepEqual(ids(stops([9, 2], true, data)), ['9:-1', '2:0', '2:1']);
});
test('a spread of two pages with panels: the anchor first', () => {
  assert.deepEqual(ids(stops([1, 2], false, data)), ['1:0', '1:1', '1:2', '2:0', '2:1']);
  assert.deepEqual(ids(stops([2, 1], true, data)), ['2:0', '2:1', '1:1', '1:0', '1:2']);
});
test('a wide page is one page and its rectangles stay in the server order', () => {
  const wide = { 7: ready([[0, 0, .6, 1], [.4, 0, .6, 1]], [1, 0]) };
  assert.deepEqual(ids(stops([7], false, wide)), ['7:0', '7:1']);
  assert.deepEqual(ids(stops([7], true, wide)), ['7:1', '7:0']);
});
test('a broken rtl list is ignored; bad rectangles are dropped keeping their indices', () => {
  const bad = { 1: ready([[0, 0, .5, 1], [.5, 0, .5, 1]], [0, 0]), 2: ready([[0, 0, .5, 1], [.5, 0, 0, 1], [.6, 0, .5, 1], [.5, 0, .5, 1]], [3, 2, 1, 0]), 3: ready([[0, 0, .5, 1]], [5]) };
  assert.deepEqual(ids(stops([1], true, bad)), ['1:0', '1:1']);
  assert.deepEqual(ids(stops([2], false, bad)), ['2:0', '2:3']);
  assert.deepEqual(ids(stops([2], true, bad)), ['2:3', '2:0']);
  assert.deepEqual(ids(stops([3], true, bad)), ['3:0']);
  assert.deepEqual(stops([1], true, { 1: ready(null, []) }), []);
});
test('pageData may be a function or a Map', () => {
  assert.equal(stops([2], false, p => data[p]).length, 2);
  assert.equal(stops([2], false, new Map(Object.entries(data).map(([k, v]) => [Number(k), v]))).length, 2);
});
test('step moves inside the scene and turns outside it', () => {
  assert.equal(step(3, 0, 1), 1); assert.equal(step(3, 1, 1), 2); assert.equal(step(3, 2, 1), TURN);
  assert.equal(step(3, 2, -1), 1); assert.equal(step(3, 0, -1), TURN);
  assert.equal(step(3, -1, 1), TURN); assert.equal(step(3, -1, -1), TURN);
  assert.equal(step(0, 0, 1), TURN); assert.equal(step(1, 0, 1), TURN); assert.equal(step(1, 0, -1), TURN);
});
test('arrive: first going forward, last going back, whole with none or the mode off', () => {
  const l = stops([1], false, data);
  assert.equal(arrive(l, true, 1, null), 0); assert.equal(arrive(l, true, 0, null), 0);
  assert.equal(arrive(l, true, -1, null), 2);
  assert.equal(arrive([], true, 1, null), -1);
  assert.equal(arrive(l, false, 1, null), -1); assert.equal(arrive(l, false, -1, { page: 1, index: 1 }), -1);
});
test('arrive: the remembered stop wins when it is in the list, by identity not position', () => {
  const l = stops([1], false, data), r = stops([1], true, data);
  assert.equal(arrive(l, true, 1, { page: 1, index: 1 }), 1);
  assert.equal(arrive(r, true, 1, { page: 1, index: 1 }), 0); // right to left: the same rectangle sits first
  assert.equal(arrive(l, true, -1, { page: 1, index: 0 }), 0);
  assert.equal(arrive(l, true, 1, { page: 2, index: 0 }), 0); // not in the list: the direction decides
  assert.equal(arrive(l, true, -1, { page: 2, index: 0 }), 2);
  assert.equal(arrive(stops([1, 3], false, data), true, 1, { page: 3, index: -1 }), 3);
});
test('stepping across pages: forward arrives first, backward arrives last', () => {
  const a = stops([1], false, data), b = stops([2], false, data);
  let at = arrive(a, true, 1, null);
  while (step(a.length, at, 1) !== TURN) at = step(a.length, at, 1);
  assert.equal(at, a.length - 1);
  assert.equal(arrive(b, true, 1, null), 0);
  assert.equal(arrive(a, true, -1, null), a.length - 1);
  assert.equal(arrive(stops([3], false, data), true, -1, null), -1); // a page without panels shows whole
});
test('findStop', () => {
  const l = stops([1, 3], false, data);
  assert.equal(findStop(l, 1, 2), 2); assert.equal(findStop(l, 3, -1), 3); assert.equal(findStop(l, 3, 0), -1);
});
test('nearest: the smallest rectangle holding the point, else the closest, on that page', () => {
  const l = stops([1, 2], false, data);
  assert.equal(nearest(l, 1, .2, .2), 0); assert.equal(nearest(l, 1, .8, .2), 1); assert.equal(nearest(l, 1, .5, .9), 2);
  assert.equal(nearest(l, 2, .5, .1), 3); assert.equal(nearest(l, 2, .5, .9), 4);
  const gap = [{ page: 1, index: 0, rect: [0, 0, .3, .3] }, { page: 1, index: 1, rect: [.7, .7, .3, .3] }];
  assert.equal(nearest(gap, 1, .35, .35), 0); assert.equal(nearest(gap, 1, .6, .6), 1);
  const nested = [{ page: 1, index: 0, rect: [0, 0, 1, 1] }, { page: 1, index: 1, rect: [.2, .2, .2, .2] }];
  assert.equal(nearest(nested, 1, .3, .3), 1); assert.equal(nearest(nested, 1, .9, .9), 0);
  assert.equal(nearest([], 1, .5, .5), -1);
  assert.equal(nearest([{ page: 2, index: 0, rect: [0, 0, 1, 1] }], 1, .5, .5), 0); // no stop on that page: any
});
test('fit: centred, a margin of 4 percent of the shorter side, capped at 8 times', () => {
  const v = { w: 1000, h: 800 }, m = 32;
  const f = fit({ x: 100, y: 100, w: 400, h: 200 }, v);
  assert.ok(Math.abs(f.scale - (1000 - 2 * m) / 400) < 1e-9); // the width limits
  assert.ok(Math.abs(f.tx + f.scale * 300 - 500) < 1e-9); assert.ok(Math.abs(f.ty + f.scale * 200 - 400) < 1e-9);
  const tall = fit({ x: 0, y: 0, w: 200, h: 700 }, v);
  assert.ok(Math.abs(tall.scale - (800 - 2 * m) / 700) < 1e-9); // the height limits
  const tiny = fit({ x: 10, y: 10, w: 20, h: 20 }, v);
  assert.equal(tiny.scale, 8);
  const whole = fit({ x: 0, y: 0, w: 1000, h: 800 }, v);
  assert.ok(whole.scale < 1 && whole.scale > .9);
});
