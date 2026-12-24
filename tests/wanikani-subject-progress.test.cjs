const test = require('node:test');
const {assert, loadTypeScript} = require('./wanikani-session-harness.cjs');

const {subjectProgress, wrapUpOrder} = loadTypeScript('src/rn/ui/review/review-session.ts');

const onePart = (n) => Array.from({length: n}, (_, index) => ({index, part: 'meaning'}));

const twoPart = (n) => [
  ...Array.from({length: n}, (_, index) => ({index, part: 'meaning'})),
  ...Array.from({length: n}, (_, index) => ({index, part: 'reading'})),
];

test('meaning-only subjects advance one subject per prompt', () => {
  const order = onePart(5);
  assert.deepEqual(subjectProgress(order, 0), {done: 0, total: 5});
  assert.deepEqual(subjectProgress(order, 1), {done: 1, total: 5});
  assert.deepEqual(subjectProgress(order, 4), {done: 4, total: 5});
  assert.deepEqual(subjectProgress(order, 5), {done: 5, total: 5});
});

test('two-part subjects stay incomplete until their later prompt is passed', () => {
  const order = twoPart(20);
  assert.deepEqual(subjectProgress(order, 0), {done: 0, total: 20});
  assert.deepEqual(subjectProgress(order, 19), {done: 0, total: 20});
  assert.deepEqual(subjectProgress(order, 20), {done: 0, total: 20});
  assert.deepEqual(subjectProgress(order, 21), {done: 1, total: 20});
  assert.deepEqual(subjectProgress(order, 30), {done: 10, total: 20});
  assert.deepEqual(subjectProgress(order, 39), {done: 19, total: 20});
  assert.deepEqual(subjectProgress(order, 40), {done: 20, total: 20});
});

test('a re-queued retry keeps its subject incomplete until the retry is passed', () => {
  const order = [
    {index: 0, part: 'meaning'},
    {index: 1, part: 'meaning'},
    {index: 0, part: 'reading'},
    {index: 1, part: 'reading'},
    {index: 0, part: 'reading'},
  ];
  assert.deepEqual(subjectProgress(order, 2), {done: 0, total: 2});
  assert.deepEqual(subjectProgress(order, 3), {done: 0, total: 2});
  assert.deepEqual(subjectProgress(order, 4), {done: 1, total: 2});
  assert.deepEqual(subjectProgress(order, 5), {done: 2, total: 2});
});

test('wrap-up-trimmed order shrinks total to the kept subjects', () => {
  const full = twoPart(30);
  const trimmed = wrapUpOrder(full, 3);
  assert.deepEqual(subjectProgress(full, 3), {done: 0, total: 30});
  assert.deepEqual(subjectProgress(trimmed, 3), {done: 0, total: 10});
  assert.deepEqual(subjectProgress(trimmed, trimmed.length), {done: 10, total: 10});
});

test('cursor at or past the end reports done equal to total, and empty order reports zeros', () => {
  const order = twoPart(4);
  assert.deepEqual(subjectProgress(order, order.length), {done: 4, total: 4});
  assert.deepEqual(subjectProgress(order, order.length + 5), {done: 4, total: 4});
  assert.deepEqual(subjectProgress([], 0), {done: 0, total: 0});
});
