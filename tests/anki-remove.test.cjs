/**
 * Removing a word from Anki, against the real `useAnkiExport` store and `removalCopy` module: the
 * add → remove → add walk, the guards a removal runs under, and what the confirmation says.
 */
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const test = require('node:test');
const vm = require('node:vm');
const ts = require('typescript');

const root = path.resolve(__dirname, '..');

function loadTypeScript(relativePath, mockedRequire = () => ({})) {
  const source = fs.readFileSync(path.join(root, relativePath), 'utf8');
  const javascript = ts.transpileModule(source, {
    compilerOptions: {module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2020},
  }).outputText;
  const module = {exports: {}};
  new vm.Script(`(function (require, module, exports, setTimeout) { ${javascript}\n})`, {filename: relativePath})
    .runInThisContext()(mockedRequire, module, module.exports, (run) => {
      timers.push(run);
    });
  return module.exports;
}

let timers = [];
const entry = {id: 1, primary: '食べる', kana: ['たべる'], glosses: ['to eat'], pos: []};
const note = {noteId: 100, cardCount: 1};
const planOf = (notes, extra = {}) => ({notes, decks: notes.length ? ['Gaten'] : [], keptMatches: 0, ...extra});

function deferred() {
  let resolve;
  let reject;
  const promise = new Promise((yes, no) => { resolve = yes; reject = no; });
  return {promise, resolve, reject};
}

/** A store over a fake AnkiDroid holding `notes`; `calls` records what was asked to be deleted. */
function load() {
  timers = [];
  const anki = {
    notes: [], deck: 'Gaten', calls: [], plan: null, remove: null, kept: false,
  };
  const bridge = {
    status: async () => 'ready',
    getPreferences: async () => ({deckName: anki.deck, tags: '', modelId: null, modelFields: [], fieldSources: [], front: '', back: '', css: ''}),
    isDuplicate: async () => anki.notes.length > 0 || anki.kept,
    addNote: async () => { anki.notes = [note]; return 'added'; },
    removalPlan: async () => (anki.plan ? anki.plan() : planOf(anki.notes)),
    removeNotes: async (card, ids) => {
      anki.calls.push(Array.from(ids));
      if (anki.remove) await anki.remove();
      anki.notes = [];
    },
  };
  const store = loadTypeScript('src/rn/ui/search/useAnkiExport.ts', (name) => {
    if (name === 'react') return {useSyncExternalStore: () => undefined};
    if (name === './frequentLookups') return loadTypeScript('src/rn/ui/search/frequentLookups.ts');
    if (name === '../../native/GatenAnki') return bridge;
    if (name === '../../native/GatenDict') {
      return {displayHeadword: (item) => item.headword || item.primary};
    }
    if (name === '../../native/GatenHaptics') return {play: async () => {}};
    throw new Error(`Unexpected import: ${name}`);
  });
  return {store, anki, kind: () => store.exportStateFor(entry.id).kind, state: () => store.exportStateFor(entry.id)};
}

const flush = () => new Promise((resolve) => setImmediate(resolve));
const finishCelebration = () => timers.splice(0).forEach((run) => run());

test('add, confirm, remove, add again', async () => {
  const {store, anki, kind, state} = load();
  await store.addToAnki(entry);
  assert.equal(kind(), 'done');
  await store.requestRemoval(entry);
  assert.equal(state().confirm, undefined, 'no removal while the Added cue is up');
  finishCelebration();

  await store.requestRemoval(entry);
  assert.equal(state().confirm.notes.length, 1);
  assert.deepEqual(anki.calls, [], 'asking deletes nothing');

  await store.confirmRemoval(entry);
  assert.equal(kind(), 'idle');
  assert.deepEqual(anki.calls, [[100]]);

  await store.addToAnki(entry);
  assert.equal(kind(), 'done');
});

test('cancel deletes nothing and keeps Remove', async () => {
  const {store, anki, state} = load();
  anki.notes = [note];
  await store.prepareExport(entry);
  await store.requestRemoval(entry);
  store.cancelRemoval(entry.id);
  assert.equal(state().kind, 'done');
  assert.equal(state().confirm, undefined);
  await store.confirmRemoval(entry);
  assert.deepEqual(anki.calls, []);
});

test('a removal under way refuses a second tap, an add and a re-check, and wins over a settings change', async () => {
  const {store, anki, kind} = load();
  anki.notes = [note];
  await store.prepareExport(entry);
  await store.requestRemoval(entry);
  const gate = deferred();
  anki.remove = () => gate.promise;
  const running = store.confirmRemoval(entry);
  assert.equal(kind(), 'removing');
  await store.confirmRemoval(entry);
  await store.requestRemoval(entry);
  await store.addToAnki(entry);
  anki.deck = 'Other';
  await store.refreshAnkiStatus();
  await store.prepareExport(entry);
  await flush();
  assert.equal(kind(), 'removing');
  assert.deepEqual(anki.calls, [[100]]);
  gate.resolve();
  await running;
  assert.equal(kind(), 'idle');
});

test('a failed removal keeps Remove with the reason, and can be retried', async () => {
  const {store, anki, state} = load();
  anki.notes = [note];
  await store.prepareExport(entry);
  await store.requestRemoval(entry);
  anki.remove = async () => { throw new Error('Could not remove the word from Anki'); };
  await store.confirmRemoval(entry);
  assert.equal(state().kind, 'done');
  assert.equal(state().removeError, 'Could not remove the word from Anki');
  anki.remove = null;
  await store.requestRemoval(entry);
  await store.confirmRemoval(entry);
  assert.equal(state().kind, 'idle');
});

test('a failed read of the notes reports it and deletes nothing', async () => {
  const {store, anki, state} = load();
  anki.notes = [note];
  await store.prepareExport(entry);
  anki.plan = async () => { throw new Error('Anki denied access'); };
  await store.requestRemoval(entry);
  assert.equal(state().removeError, 'Anki denied access');
  assert.deepEqual(anki.calls, []);
});

test('a word already gone from Anki goes back to Add', async () => {
  const {store, anki, kind} = load();
  anki.notes = [note];
  await store.prepareExport(entry);
  anki.notes = [];
  await store.requestRemoval(entry);
  assert.equal(kind(), 'idle');
});

test('another word on the same first field is never sent for deletion', async () => {
  const {store, anki, state} = load();
  anki.notes = [note];
  await store.prepareExport(entry);
  anki.plan = async () => planOf([], {keptMatches: 1});
  await store.requestRemoval(entry);
  await store.confirmRemoval(entry);
  assert.deepEqual(anki.calls, []);
  assert.equal(state().confirm.keptMatches, 1);
});

test('when a match is kept, the word still reads as in Anki after removal', async () => {
  const {store, anki, state} = load();
  anki.notes = [note];
  anki.kept = true;
  await store.prepareExport(entry);
  anki.plan = async () => planOf([note], {keptMatches: 1});
  await store.requestRemoval(entry);
  await store.confirmRemoval(entry);
  assert.equal(state().kind, 'done');
  assert.equal(state().outcome, 'duplicate');
});

const {removalCopy} = loadTypeScript('src/rn/ui/search/removalCopy.ts');

test('one note is confirmed in one line, however many cards or kept matches it has', () => {
  for (const plan of [planOf([note]), planOf([{...note, cardCount: 2}], {keptMatches: 2})]) {
    assert.deepEqual({...removalCopy(plan)}, {
      title: 'Remove from Anki?',
      body: 'Its review history will be deleted too.',
      deck: {names: 'Gaten', label: 'Deck: Gaten'},
      confirmLabel: 'Remove',
    });
  }
});

test('more than one note says how many cards go, in the same line', () => {
  const copy = removalCopy(planOf([note, {noteId: 101, cardCount: 2}]));
  assert.equal(copy.body, '3 cards and their review history will be deleted.');
});

test('several decks share the one deck line, and unknown decks leave it out', () => {
  const copy = removalCopy(planOf([note], {decks: ['Core', 'Japanese::Mining']}));
  assert.deepEqual({...copy.deck}, {names: 'Core, Japanese::Mining', label: 'Decks: Core, Japanese::Mining'});
  assert.equal(removalCopy(planOf([note], {decks: []})).deck, null);
});

test('with nothing safe to delete there is no confirm action', () => {
  const copy = removalCopy(planOf([], {keptMatches: 1}));
  assert.equal(copy.body, "Anki's match is a different word, so Gaten won't delete it.");
  assert.equal(copy.confirmLabel, null);
});

test('Undo of an add deletes only the note the add wrote', async () => {
  const {store, anki, kind} = load();
  const since = 1000;
  anki.plan = () => planOf([{noteId: 1500, cardCount: 1}]);
  await store.addToAnki(entry);
  finishCelebration();
  const result = await store.undoAdd(entry, since);
  assert.deepEqual(result, {removed: true});
  assert.deepEqual(anki.calls, [[1500]]);
  assert.equal(kind(), 'idle');
});

test('Undo of an add never deletes a note older than the add', async () => {
  const {store, anki, kind} = load();
  anki.plan = () => planOf([{noteId: 500, cardCount: 1}, {noteId: 1500, cardCount: 1}]);
  await store.addToAnki(entry);
  const result = await store.undoAdd(entry, 1000);
  assert.equal(result.removed, false);
  assert.match(result.error, /already in Anki/);
  assert.deepEqual(anki.calls, []);
  assert.equal(kind(), 'done');
});

test('Undo of an add that wrote nothing, or of a duplicate, deletes nothing', async () => {
  const {store, anki} = load();
  assert.deepEqual(await store.undoAdd(entry, 0), {removed: false});
  anki.notes = [note];
  await store.prepareExport(entry);
  assert.deepEqual(await store.undoAdd(entry, 0), {removed: false}, 'a duplicate was never written by the add');
  assert.deepEqual(anki.calls, []);
});

test('a failed Undo of an add reports why and keeps the word in Anki', async () => {
  const {store, anki, kind} = load();
  anki.plan = () => planOf([{noteId: 1500, cardCount: 1}]);
  await store.addToAnki(entry);
  anki.remove = async () => { throw new Error('AnkiDroid refused'); };
  const result = await store.undoAdd(entry, 1000);
  assert.deepEqual(result, {removed: false, error: 'AnkiDroid refused'});
  assert.equal(kind(), 'done');
});

test('Undo of an add refuses while a write for the word is under way', async () => {
  const {store, anki, kind} = load();
  await store.addToAnki(entry);
  finishCelebration();
  const gate = deferred();
  anki.plan = () => planOf([{noteId: 1500, cardCount: 1}]);
  anki.remove = () => gate.promise;
  const first = store.undoAdd(entry, 1000);
  await flush();
  assert.equal(kind(), 'removing');
  const second = await store.undoAdd(entry, 1000);
  assert.equal(second.removed, false);
  assert.ok(second.error);
  gate.resolve();
  assert.deepEqual(await first, {removed: true});
  assert.deepEqual(anki.calls, [[1500]]);
});
