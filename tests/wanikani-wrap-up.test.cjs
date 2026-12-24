/**
 * Wrap up: at most ten subjects are left to finish, the one on screen and the half-done ones first;
 * tapping again restores the queue in order. Pure helpers, then the real store.
 */
const test = require('node:test');
const {assert, loadTypeScript, item, until, openReviews, session} = require('./wanikani-session-harness.cjs');

const {wrapUpOrder, restoreOrder, WRAP_UP_SUBJECTS} = loadTypeScript('src/rn/ui/review/review-session.ts');

const subjectsOf = (order) => [...new Set(order.map((p) => p.index))];
/** The subjects with a prompt at or after the cursor. */
const owedAt = (order, cursor) => subjectsOf(order.slice(cursor)).sort((a, b) => a - b);
const range = (n) => Array.from({length: n}, (_, index) => index);
/** Meanings 0..n-1, then readings 0..n-1: every subject has two parts, far apart. */
const twoPart = (n) => [
  ...Array.from({length: n}, (_, index) => ({index, part: 'meaning'})),
  ...Array.from({length: n}, (_, index) => ({index, part: 'reading'})),
];

test('three half-done subjects and plenty waiting leave ten to finish', () => {
  const order = twoPart(30);
  const trimmed = wrapUpOrder(order, 3); // meanings of 0,1,2 answered; 3 on screen
  assert.equal(WRAP_UP_SUBJECTS, 10);
  // half-done: 0,1,2; on screen: 3; the queue fills the other six places.
  assert.deepEqual(owedAt(trimmed, 3), range(10));
  assert.equal(trimmed.length, 20, 'every kept subject keeps both parts');
  const positions = trimmed.map((p) => order.indexOf(p));
  assert.deepEqual(positions, [...positions].sort((a, b) => a - b), 'relative order is untouched');
  assert.deepEqual(trimmed.slice(0, 4), order.slice(0, 4), 'the prompt on screen and behind it stay');
});

test('the untouched subject on screen counts toward the ten', () => {
  const trimmed = wrapUpOrder(twoPart(30), 0);
  assert.deepEqual(owedAt(trimmed, 0), range(10));
  // On screen from the back of the queue, so queue order alone would not have reached it.
  const order = [{index: 20, part: 'meaning'}, ...twoPart(20), {index: 20, part: 'reading'}];
  assert.deepEqual(owedAt(wrapUpOrder(order, 0), 0), [...range(9), 20]);
});

test('ten or more half-done subjects are all kept and nothing new starts', () => {
  const order = twoPart(30);
  // meanings of 0..11 answered; 12, untouched, on screen.
  const trimmed = wrapUpOrder(order, 12);
  assert.deepEqual(owedAt(trimmed, 12), range(13), 'the half-done ones and the one on screen');
  assert.deepEqual(trimmed.slice(0, 13), order.slice(0, 13));
  assert.equal(trimmed.length, 26);
  assert.deepEqual(restoreOrder(order, trimmed, 12), order, 'toggling back restores the full queue');
  // Exactly ten half-done: only the one on screen joins them.
  assert.deepEqual(owedAt(wrapUpOrder(order, 10), 10), range(11));
});

test('finished subjects behind the reader stay and take none of the ten places', () => {
  const order = [{index: 30, part: 'meaning'}, {index: 30, part: 'reading'}, ...twoPart(30)];
  const trimmed = wrapUpOrder(order, 2);
  assert.deepEqual(trimmed.slice(0, 2), order.slice(0, 2));
  assert.deepEqual(owedAt(trimmed, 2), range(10));
});

test('a short queue and a started-only tail are kept as they are', () => {
  const order = twoPart(4);
  assert.deepEqual(wrapUpOrder(order, 0), order);
  const late = wrapUpOrder(twoPart(20), 20); // every meaning answered, readings left
  assert.equal(late.length, 40, 'nothing new to start, so nothing is dropped');
  const none = wrapUpOrder(twoPart(30), 0, 0);
  assert.deepEqual(subjectsOf(none), [0], 'with no allowance only the screen subject stays');
});

test('restoring brings every dropped prompt back after the reader, in order, none twice', () => {
  const full = twoPart(30);
  const trimmed = wrapUpOrder(full, 3);
  // The reader answered up to cursor 8 of the trimmed queue, then taps again.
  const restored = restoreOrder(full, trimmed, 8);
  assert.equal(restored.length, full.length);
  assert.deepEqual(restored.slice(0, 9), trimmed.slice(0, 9));
  const keys = restored.map((p) => `${p.index}:${p.part}`);
  assert.equal(new Set(keys).size, keys.length);
  const tail = restored.slice(9).map((p) => full.indexOf(p));
  assert.deepEqual(tail, [...tail].sort((a, b) => a - b), 'the rest follow the full queue order');
  assert.deepEqual(restoreOrder(full, full, 5), full, 'restoring an untouched queue changes nothing');
});

async function open(count) {
  const items = Array.from({length: count}, (_, i) => item(i + 1, {meanings: [`m${i + 1}`], primaryMeaning: `m${i + 1}`}));
  return openReviews({
    reviewQueue: async () => ({status: 'available', items}),
  });
}

async function answer(store) {
  const s = session(store);
  store.wkEntry(s.part === 'meaning' ? s.items[s.index].meanings[0] : s.items[s.index].readings[0]);
  store.wkCheck();
  await until(() => session(store).phase === 'correct', 'right answer');
  store.wkContinue();
}

test('the store trims on wrap-up, restores on the second tap, and ends with the summary', async () => {
  const store = await open(30);
  const full = session(store).order;
  assert.equal(session(store).totalParts, 60);
  for (let step = 0; step < 3; step += 1) {
    await answer(store);
    await until(() => session(store).phase === 'answering', 'next prompt');
  }
  store.wkToggleWrapUp();
  const wrapped = session(store);
  assert.equal(wrapped.wrapUp, true);
  assert.equal(wrapped.fullOrder, full);
  assert.equal(wrapped.order.length, wrapped.totalParts);
  assert.equal(subjectsOf(wrapped.order.slice(wrapped.cursor)).length, 10, 'ten subjects left to finish');
  assert.equal(wrapped.cursor, 3, 'the reader stays on the same prompt');
  assert.deepEqual(wrapped.order.slice(0, 4), full.slice(0, 4));

  store.wkToggleWrapUp();
  const back = session(store);
  assert.equal(back.wrapUp, false);
  assert.equal(back.fullOrder, null);
  assert.deepEqual(back.order, full, 'tapping again restores the queue in order');
  assert.equal(back.totalParts, 60);
  assert.equal(back.cursor, 3);

  store.wkToggleWrapUp();
  const left = session(store).totalParts - session(store).cursor;
  for (let step = 0; step < left; step += 1) {
    assert.notEqual(store.getState().step.kind, 'wkHome');
    await answer(store);
    if (step < left - 1) await until(() => session(store)?.phase === 'answering' && store.getState().step.kind === 'wkReview', 'next');
  }
  await until(() => store.getState().step.kind !== 'wkReview', 'the session ends');
  assert.equal(store.getState().step.kind, 'wkHome', 'the normal summary: back at the hub');
});

test('wrap-up is not offered while an answer is being sent', async () => {
  let release;
  const sent = new Promise((resolve) => { release = resolve; });
  const store = await openReviews({
    reviewQueue: async () => ({status: 'available', items: [item(1, {readings: [], primaryReading: null})]}),
    queueReview: async () => { await sent; return {status: 'queued'}; },
  });
  store.wkEntry('mountain');
  store.wkCheck();
  await until(() => session(store).phase === 'correct', 'correct');
  store.wkContinue();
  await until(() => session(store).phase === 'submitting', 'the send');
  const sending = session(store);
  store.wkToggleWrapUp();
  assert.strictEqual(session(store), sending, 'nothing is reshaped under a write');
  release();
});
