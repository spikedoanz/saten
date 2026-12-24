/**
 * Session size ("Reviews per session"): the first N subjects of the due queue in their order, with
 * the meaning/reading spacing intact.
 */
const test = require('node:test');
const {assert, loadTypeScript, item, openReviews, session} = require('./wanikani-session-harness.cjs');

const helpers = loadTypeScript('src/rn/ui/review/review-session.ts');
const {takeSessionItems, SESSION_SIZES, sessionSizeLabel} = helpers;

test('the sizes are 10 to 100 in tens, then All', () => {
  assert.deepEqual([...SESSION_SIZES], [10, 20, 30, 40, 50, 60, 70, 80, 90, 100, 0]);
  assert.equal(sessionSizeLabel(0), 'All');
  assert.equal(sessionSizeLabel(40), '40');
});

test('a session takes the front of the queue, in its order', () => {
  const queue = Array.from({length: 25}, (_, i) => i);
  assert.deepEqual(takeSessionItems(queue, 10), queue.slice(0, 10));
  assert.deepEqual(takeSessionItems(queue, 0), queue, 'All takes everything');
  assert.deepEqual(takeSessionItems(queue, 100), queue, 'a size above the queue takes the whole queue');
  assert.notEqual(takeSessionItems(queue, 0), queue, 'a copy, never the queue itself');
});

test('the store honours the stored size, keeps the gap spacing, and defaults to all', async () => {
  const items = Array.from({length: 40}, (_, i) => item(i + 1));
  const sized = await openReviews({
    reviewQueue: async () => ({status: 'available', items}),
    getReviewPreferences: async () => ({sessionSize: 20}),
  });
  const s = session(sized);
  assert.equal(s.items.length, 20);
  assert.deepEqual(s.items.map((i) => i.subjectId), items.slice(0, 20).map((i) => i.subjectId));
  assert.equal(s.totalParts, 40);
  const at = new Map();
  s.order.forEach((p, position) => at.set(`${p.index}:${p.part}`, position));
  for (let index = 0; index < 20; index += 1) {
    const gap = Math.abs(at.get(`${index}:reading`) - at.get(`${index}:meaning`));
    assert.ok(gap >= 2, `subject ${index} is never asked back to back`);
  }

  const all = await openReviews({reviewQueue: async () => ({status: 'available', items})});
  assert.equal(session(all).items.length, 40, 'a bridge with no answer leaves All');
});
