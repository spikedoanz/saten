/**
 * Undo in the Anki review session, against the real review store over a fake bridge that holds
 * ratings the way the native one does: counters, what undo pops, and every moment that sends.
 */
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const test = require('node:test');
const {mock} = test;
const vm = require('node:vm');
const ts = require('typescript');

const root = path.resolve(__dirname, '..');

// The store waits a minute before sending; no test should.
test.beforeEach(() => mock.timers.enable({apis: ['setTimeout']}));
test.afterEach(() => mock.timers.reset());

function loadTypeScript(relativePath, mockedRequire) {
  const source = fs.readFileSync(path.join(root, relativePath), 'utf8');
  const javascript = ts.transpileModule(source, {
    compilerOptions: {module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2020},
  }).outputText;
  const module = {exports: {}};
  new vm.Script(`(function (require, module, exports) { ${javascript}\n})`, {filename: relativePath})
    .runInThisContext()(mockedRequire, module, module.exports);
  return module.exports;
}

const settle = async () => {
  for (let i = 0; i < 5; i += 1) await new Promise((resolve) => setImmediate(resolve));
};

const MAX_BATCH = 8;

/** AnkiDroid with `count` due cards, behind a bridge that holds ratings until it sends them. */
function fakeAnki(count) {
  const anki = {
    queue: Array.from({length: count}, (_, i) => i + 1),
    held: [], sent: [], seq: 0, token: 0, armed: null, broken: false, calls: [],
  };
  const through = () => (anki.held.length ? anki.held[0].seq - 1 : anki.seq);
  const rejection = () => Object.assign(new Error('boom'), {
    code: 'ANKI_PROVIDER', userInfo: {unsent: anki.held.length, flushedThrough: through()},
  });
  const send = (keep = 0) => {
    while (anki.held.length > keep) {
      if (anki.broken) throw rejection();
      const rating = anki.held.shift();
      anki.queue.splice(anki.queue.indexOf(rating.noteId), 1);
      // Again keeps the card due, at the end of the queue.
      if (rating.ease === 1) anki.queue.push(rating.noteId);
      anki.sent.push([rating.noteId, rating.ease]);
    }
  };
  const remaining = () => {
    if (anki.uncertainRemaining) return null;
    const leaving = anki.held.filter((r) => r.ease !== 1).length;
    const left = anki.queue.length - leaving;
    return left >= 1 ? left : null;
  };
  const serve = (noteId) => {
    anki.armed = {token: ++anki.token, noteId};
    return {
      token: anki.token,
      noteId,
      ord: 0,
      buttonLabels: ['1m', '6m', '10m', '4d'],
      mediaFiles: [],
      remaining: remaining(),
    };
  };
  anki.bridge = {
    nextCard: async () => {
      anki.calls.push('nextCard');
      const unheld = () => anki.queue.slice(0, MAX_BATCH).find((id) => !anki.held.some((r) => r.noteId === id));
      if (anki.held.length > MAX_BATCH) send(1);
      if (unheld() == null && anki.held.length > 1) send(1);
      // At the deck's end an Again is sent too, so its card comes back.
      if (unheld() == null && anki.held.at(-1)?.ease === 1) send();
      const noteId = unheld();
      return noteId == null
        ? {kind: 'empty', flushedThrough: through()}
        : {kind: 'due', ...serve(noteId), flushedThrough: through()};
    },
    card: async (noteId, ord) => ({
      noteId, modelId: 1, ord, deckName: 'Gaten', question: `q${noteId}`, answer: `a${noteId}`,
      css: '', fieldNames: [], fields: [], typedAnswer: false,
    }),
    getPreferences: async () => null,
    grade: async (token, ease) => {
      if (anki.armed?.token !== token) return {result: 'ignored', flushedThrough: through()};
      anki.held.push({seq: ++anki.seq, noteId: anki.armed.noteId, ease});
      anki.armed = null;
      return {result: 'held', seq: anki.seq, flushedThrough: through()};
    },
    undo: async () => {
      const rating = anki.held.pop();
      return rating == null
        ? {kind: 'nothing', flushedThrough: through()}
        : {kind: 'undone', seq: rating.seq, ...serve(rating.noteId), flushedThrough: through()};
    },
    flush: async () => {
      anki.calls.push('flush');
      send();
      return {flushedThrough: through()};
    },
  };
  return anki;
}

function load(count) {
  const anki = fakeAnki(count);
  const local = (file) => loadTypeScript(`src/rn/ui/review/${file}.ts`, () => ({}));
  const {reviewStore: store, ankiSessionProgress} = loadTypeScript('src/rn/ui/review/review-store.ts', (name) => {
    if (name === './wanikani-romaji' || name === './wanikani-lesson-steps' ||
        name === './review-session' || name === './meaning-match' || name === './sentence-card') {
      return loadTypeScript(`src/rn/ui/review/${name.slice(2)}.ts`, (inner) => local(inner.slice(2)));
    }
    if (name === '../../native/GatenAnki') return anki.bridge;
    if (name === '../anki/useAnkiDecks') {
      return {
        loadAnkiDecks: async () => {},
        getAnkiDecks: () => ({failure: null, decks: [], studyDecks: [], configuredDeckName: ''}),
      };
    }
    if (name === '../support/support-moments') return {noteSupportMoment: () => {}};
    if (name === '../../native/GatenWaniKani') return {};
    if (name === '../analytics/useWaniKaniStats') return {};
    if (name === '../wanikani/useLookupProgressSync') return {};
    throw new Error(`Unexpected import: ${name}`);
  });
  const step = () => store.getState().step;
  const view = () => {
    const {card, remaining, initialTotal, revealed} = step();
    return {note: card.noteId, remaining, initialTotal, revealed};
  };
  const rate = async (ease = 3) => {
    store.reveal();
    store.grade(step(), ease);
    await settle();
  };
  const undo = async () => {
    store.undo();
    await settle();
  };
  const start = async () => {
    store.startDeck({id: 1, name: 'Gaten', newCount: count, learnCount: 0, reviewCount: 0});
    await settle();
  };
  return {store, anki, step, view, rate, undo, start, ankiSessionProgress, canUndo: () => store.getState().canUndo};
}

test('a rating is held, not sent, and undo shows its card again with remaining restored', async () => {
  const {anki, view, rate, undo, start, canUndo} = load(5);
  await start();
  assert.equal(canUndo(), false);
  assert.deepEqual(view(), {note: 1, remaining: 5, initialTotal: 5, revealed: false});

  await rate(1);
  assert.deepEqual(view(), {note: 2, remaining: 5, initialTotal: 5, revealed: false});
  await rate(3);
  assert.deepEqual(view(), {note: 3, remaining: 4, initialTotal: 5, revealed: false});
  assert.deepEqual(anki.sent, []);
  assert.equal(canUndo(), true);

  await undo();
  assert.deepEqual(view(), {note: 2, remaining: 5, initialTotal: 5, revealed: false});
  await undo();
  assert.deepEqual(view(), {note: 1, remaining: 5, initialTotal: 5, revealed: false});
  assert.equal(canUndo(), false);
  assert.deepEqual(anki.held, []);

  await rate(4);
  assert.deepEqual(view(), {note: 2, remaining: 4, initialTotal: 5, revealed: false});
});

test('startDeck sends what an earlier session left before reading the queue', async () => {
  const {anki, start} = load(3);
  anki.held.push({seq: ++anki.seq, noteId: 1, ease: 2});
  await start();
  assert.deepEqual(anki.calls, ['flush', 'nextCard']);
  assert.deepEqual(anki.sent, [[1, 2]]);
});

test('undo steps back through the batch, and one rating stays undoable past its end', async () => {
  const {anki, view, rate, undo, start, canUndo} = load(12);
  await start();
  for (let i = 0; i < 7; i += 1) await rate();
  for (let i = 0; i < 7; i += 1) await undo();
  assert.equal(view().note, 1);
  assert.equal(view().remaining, 12);
  assert.equal(canUndo(), false);

  for (let i = 0; i < 8; i += 1) await rate();
  assert.deepEqual(anki.sent.map(([id]) => id), [1, 2, 3, 4, 5, 6, 7]);
  assert.deepEqual(view(), {note: 9, remaining: 4, initialTotal: 12, revealed: false});
  assert.equal(canUndo(), true);

  await undo();
  assert.deepEqual(view(), {note: 8, remaining: 5, initialTotal: 12, revealed: false});
  assert.equal(canUndo(), false);
});

test('a finished deck keeps the last rating, which can still be undone', async () => {
  const {store, anki, step, view, rate, undo, start, canUndo} = load(2);
  await start();
  await rate(2);
  await rate(4);
  assert.equal(step().kind, 'done');
  assert.deepEqual(anki.sent, [[1, 2]]);
  assert.equal(canUndo(), true);

  await undo();
  assert.deepEqual(view(), {note: 2, remaining: 1, initialTotal: 2, revealed: false});
  assert.equal(canUndo(), false);

  await rate(3);
  assert.equal(step().kind, 'done');
  assert.deepEqual(anki.sent, [[1, 2]]);
  store.changeDeck();
  await settle();
  assert.deepEqual(anki.sent, [[1, 2], [2, 3]]);
  assert.equal(step().kind, 'decks');
  assert.equal(canUndo(), false);
});

test('Again on the last card sends it and shows it again with 1 remaining and nothing to undo', async () => {
  const {anki, view, rate, start, canUndo} = load(2);
  await start();
  await rate(3);
  await rate(1);
  assert.deepEqual(anki.sent, [[1, 3], [2, 1]]);
  assert.deepEqual(view(), {note: 2, remaining: 1, initialTotal: 2, revealed: false});
  assert.equal(canUndo(), false);
});

for (const [trigger, run] of [
  ['leaving the app', (store) => store.onPaused()],
  ['a minute idle', () => mock.timers.tick(60_000)],
]) {
  test(`${trigger} on a finished deck sends the last rating and ends its undo`, async () => {
    const {store, anki, step, rate, start, canUndo} = load(1);
    await start();
    await rate();
    assert.equal(step().kind, 'done');
    assert.deepEqual(anki.sent, []);

    run(store);
    await settle();
    assert.deepEqual(anki.sent, [[1, 3]]);
    assert.equal(step().kind, 'done');
    assert.equal(canUndo(), false);
  });
}

test('leaving the app sends; coming back keeps the card and the remaining count, with nothing to undo', async () => {
  const {store, anki, view, rate, start, canUndo} = load(5);
  await start();
  await rate();
  store.reveal();
  store.onPaused();
  await settle();
  assert.deepEqual(anki.sent, [[1, 3]]);
  assert.equal(canUndo(), false);

  store.onResumed();
  await settle();
  assert.deepEqual(view(), {note: 2, remaining: 4, initialTotal: 5, revealed: true});
});

test('leaving the deck sends the held ratings', async () => {
  const {store, anki, step, rate, start, canUndo} = load(5);
  await start();
  await rate();
  store.changeDeck();
  await settle();
  assert.deepEqual(anki.sent, [[1, 3]]);
  assert.equal(step().kind, 'decks');
  assert.equal(canUndo(), false);
});

test('a minute without a rating sends, and the card on screen can still be rated', async () => {
  const {anki, view, rate, start, canUndo} = load(5);
  await start();
  await rate();
  mock.timers.tick(59_000);
  await settle();
  assert.deepEqual(anki.sent, []);
  await rate();
  mock.timers.tick(59_000);
  await settle();
  assert.deepEqual(anki.sent, [], 'a rating restarts the wait');
  mock.timers.tick(1_000);
  await settle();
  assert.equal(anki.sent.length, 2);
  assert.equal(canUndo(), false);

  await rate();
  assert.deepEqual(view(), {note: 4, remaining: 2, initialTotal: 5, revealed: false});
});

test('a failed send shows the error with the ratings kept, and retry sends them', async () => {
  const {store, anki, step, view, rate, start} = load(2);
  await start();
  await rate();
  anki.broken = true;
  await rate();
  assert.equal(step().kind, 'failed');
  assert.equal(step().failure, 'PROVIDER');
  assert.equal(step().unsent, 2);
  assert.equal(anki.held.length, 2);

  anki.broken = false;
  anki.queue.push(3);
  store.retry();
  await settle();
  assert.deepEqual(anki.sent, [[1, 3], [2, 3]]);
  assert.deepEqual(view(), {note: 3, remaining: 1, initialTotal: 2, revealed: false});
});

test('a second tap on a spent card counts nothing', async () => {
  const {store, anki, step, view, start} = load(3);
  await start();
  const first = step();
  store.grade(first, 3);
  await settle();
  store.grade(first, 3);
  await settle();
  assert.equal(anki.held.length, 1);
  assert.equal(view().remaining, 2, 'the ignored rating is not counted');
});

test('uncertain remaining falls back honestly and progress formats remaining', async () => {
  const {anki, view, start, rate, ankiSessionProgress} = load(4);
  anki.uncertainRemaining = true;
  await start();
  assert.deepEqual(view(), {note: 1, remaining: null, initialTotal: null, revealed: false});
  assert.deepEqual(ankiSessionProgress(null, null), {label: '—', value: null});

  anki.uncertainRemaining = false;
  await rate(3);
  assert.deepEqual(view(), {note: 2, remaining: 3, initialTotal: 3, revealed: false});
  assert.deepEqual(ankiSessionProgress(3, 3), {label: '3 remaining', value: 0});
  assert.deepEqual(ankiSessionProgress(1, 4), {label: '1 remaining', value: 0.75});
});
