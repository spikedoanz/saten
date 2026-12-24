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
  const run = new vm.Script(`(function (require, module, exports) { ${javascript}\n})`, {
    filename: relativePath,
  }).runInThisContext();
  run(mockedRequire, module, module.exports);
  return module.exports;
}

const model = loadTypeScript('src/rn/ui/search/frequentLookups.ts');

test('the count chip shows from the second lookup', () => {
  assert.equal(model.lookupCountText(null), null);
  assert.equal(model.lookupCountText(1), null);
  assert.equal(model.lookupCountText(2), '2 lookups · 30 days');
  assert.equal(model.lookupCountText(5), '5 lookups · 30 days');
});

test('the count chip reads out as a sentence', () => {
  assert.equal(model.lookupCountLabel(5), 'Looked up 5 times in the last 30 days');
});

test('selection skips words already in Anki and keeps the first five', async () => {
  const rows = Array.from({length: 15}, (_, index) => ({id: index + 1}));
  const inAnki = new Set([1, 3, 4]);
  const kept = await model.selectFrequent(rows, async (row) => inAnki.has(row.id));
  assert.deepEqual(kept.map((row) => row.id), [2, 5, 6, 7, 8]);
});

test('selection stops asking Anki once five are kept', async () => {
  const rows = Array.from({length: 15}, (_, index) => ({id: index + 1}));
  const asked = [];
  await model.selectFrequent(rows, async (row) => {
    asked.push(row.id);
    return false;
  });
  assert.deepEqual(asked, [1, 2, 3, 4, 5]);
});

test('without AnkiDroid nothing is skipped', async () => {
  const rows = Array.from({length: 8}, (_, index) => ({id: index + 1}));
  const kept = await model.selectFrequent(rows, null);
  assert.deepEqual(kept.map((row) => row.id), [1, 2, 3, 4, 5]);
});

test('a failed duplicate check keeps the word', async () => {
  const rows = [{id: 1}, {id: 2}];
  const kept = await model.selectFrequent(rows, async (row) => {
    if (row.id === 1) throw new Error('provider gone');
    return true;
  });
  assert.deepEqual(kept.map((row) => row.id), [1]);
});

test('fewer candidates than five keeps what qualifies', async () => {
  const kept = await model.selectFrequent([{id: 1}, {id: 2}], async () => false);
  assert.equal(kept.length, 2);
});

test('hiding a word drops only that row and keeps the order', () => {
  const rows = [1, 2, 3].map((id) => ({entry: {id}, count: 2}));
  assert.deepEqual(model.withoutFrequent(rows, 2).map((row) => row.entry.id), [1, 3]);
  assert.deepEqual(model.withoutFrequent(rows, 9).map((row) => row.entry.id), [1, 2, 3]);
});

test('the snackbars name the word', () => {
  assert.equal(model.hiddenFrequentMessage('食べる'), '食べる removed from this list');
  assert.equal(model.addedFrequentMessage('食べる'), 'Added 食べる to Anki');
  assert.equal(
    model.undoAddFailedMessage('食べる', 'AnkiDroid refused.'),
    'Could not remove 食べる from Anki. AnkiDroid refused.',
  );
});

test('a row takes both swipes when idle or after a failure, and retries the add', () => {
  const at = (canAdd, kind) => model.frequentSwipeActions(canAdd, kind);
  assert.deepEqual(at(true, 'idle'), {right: 'add', left: true, busy: false});
  assert.deepEqual(at(true, 'failed'), {right: 'add', left: true, busy: false});
});

test('a word already in Anki opens the non-acting In Anki panel and still removes', () => {
  assert.deepEqual(model.frequentSwipeActions(true, 'done'), {right: 'inAnki', left: true, busy: false});
});

test('while an Anki write runs the row is busy and takes no swipe', () => {
  for (const canAdd of [true, false]) {
    for (const kind of ['busy', 'checking', 'removing']) {
      assert.deepEqual(
        model.frequentSwipeActions(canAdd, kind),
        {right: 'none', left: false, busy: true},
        `${canAdd} ${kind}`,
      );
    }
  }
});

test('without AnkiDroid a right swipe does nothing and a left swipe still removes', () => {
  for (const kind of ['idle', 'failed', 'done']) {
    assert.deepEqual(model.frequentSwipeActions(false, kind), {right: 'none', left: true, busy: false}, kind);
  }
});

test('the row follows the finger only in the directions it takes', () => {
  const width = 400;
  const all = model.frequentSwipeActions(true, 'idle');
  assert.equal(model.frequentSwipeOffset(120, width, all), 120);
  assert.equal(model.frequentSwipeOffset(-120, width, all), -120);
  assert.equal(model.frequentSwipeOffset(900, width, all), width);
  assert.equal(model.frequentSwipeOffset(-900, width, all), -width);
  const noAnki = model.frequentSwipeActions(false, 'idle');
  assert.equal(model.frequentSwipeOffset(120, width, noAnki), 0);
  assert.equal(model.frequentSwipeOffset(-120, width, noAnki), -120);
  const inAnki = model.frequentSwipeActions(true, 'done');
  assert.equal(model.frequentSwipeOffset(80, width, inAnki), 40);
  assert.equal(model.frequentSwipeOffset(900, width, inAnki), width * model.FREQUENT_SWIPE_IN_ANKI_REACH);
  const busy = model.frequentSwipeActions(true, 'busy');
  assert.equal(model.frequentSwipeOffset(120, width, busy), 0);
  assert.equal(model.frequentSwipeOffset(-120, width, busy), 0);
});

test('a release acts past 40 % of the width or on a flick, and springs back otherwise', () => {
  const width = 400;
  const all = model.frequentSwipeActions(true, 'idle');
  assert.equal(model.FREQUENT_SWIPE_ACT_FRACTION, 0.4);
  assert.equal(model.frequentSwipeArmed(159, width, all), false);
  assert.equal(model.frequentSwipeArmed(160, width, all), true);
  assert.equal(model.frequentSwipeArmed(-160, width, all), true);
  assert.equal(model.frequentSwipeOutcome(160, 0, width, all), 'add');
  assert.equal(model.frequentSwipeOutcome(-160, 0, width, all), 'remove');
  assert.equal(model.frequentSwipeOutcome(120, 0, width, all), 'none');
  assert.equal(model.frequentSwipeOutcome(-120, 0, width, all), 'none');
  // A flick acts from 20 % of the width, but only in the direction the row is moving.
  assert.equal(model.frequentSwipeOutcome(80, 1200, width, all), 'add');
  assert.equal(model.frequentSwipeOutcome(-80, -1200, width, all), 'remove');
  assert.equal(model.frequentSwipeOutcome(79, 1200, width, all), 'none');
  assert.equal(model.frequentSwipeOutcome(120, -1200, width, all), 'none');
  assert.equal(model.frequentSwipeOutcome(0, 0, 0, all), 'none');
});

test('the In Anki panel never arms or acts, and a disabled direction never acts', () => {
  const width = 400;
  const inAnki = model.frequentSwipeActions(true, 'done');
  assert.equal(model.frequentSwipeArmed(100, width, inAnki), false);
  assert.equal(model.frequentSwipeOutcome(100, 2000, width, inAnki), 'none');
  const noAnki = model.frequentSwipeActions(false, 'idle');
  assert.equal(model.frequentSwipeOutcome(300, 0, width, noAnki), 'none');
  assert.equal(model.frequentSwipeOutcome(-300, 0, width, noAnki), 'remove');
});

test('the hint shows until the first swipe, and never before flags load or on an empty list', () => {
  const show = model.showFrequentSwipeHint;
  assert.equal(show({swiped: false}, 3), true);
  assert.equal(show({swiped: true}, 3), false);
  assert.equal(show(null, 3), false);
  assert.equal(show({swiped: false}, 0), false);
});

test('a row leaves after a right swipe only when it put the word in Anki', () => {
  assert.equal(model.leavesAfterAdd('idle', 'done'), true);
  assert.equal(model.leavesAfterAdd('failed', 'done'), true);
  assert.equal(model.leavesAfterAdd('idle', 'failed'), false);
  assert.equal(model.leavesAfterAdd('idle', 'busy'), false);
  assert.equal(model.leavesAfterAdd('done', 'done'), false);
});

test('Undo of an add deletes only notes created since the swipe', () => {
  assert.deepEqual(model.notesAddedSince([{noteId: 2000}, {noteId: 2500}], 2000), [2000, 2500]);
  assert.equal(model.notesAddedSince([{noteId: 1999}, {noteId: 2500}], 2000), null);
  assert.deepEqual(model.notesAddedSince([], 2000), []);
});

test('the hint only teaches the right swipe when it can add', () => {
  assert.equal(model.frequentSwipeHint(true), 'Swipe right to add to Anki · left to remove');
  assert.equal(model.frequentSwipeHint(false), 'Swipe left to remove');
});

test('slide-out duration reflects remaining distance and release velocity within bounds', () => {
  const width = 400;
  assert.equal(model.frequentSlideDuration(160, 0, width, 1), model.FREQUENT_SLIDE_MS);
  assert.equal(model.frequentSlideDuration(-160, 0, width, -1), model.FREQUENT_SLIDE_MS);
  assert.equal(model.frequentSlideDuration(0, 0, width, 1), model.FREQUENT_SLIDE_MAX_MS);
  assert.equal(model.frequentSlideDuration(390, 0, width, 1), model.FREQUENT_SLIDE_MIN_MS);
  assert.equal(model.frequentSlideDuration(160, 2400, width, 1), model.FREQUENT_SLIDE_MIN_MS);
  const brisk = model.frequentSlideDuration(160, 1500, width, 1);
  assert.ok(brisk >= model.FREQUENT_SLIDE_MIN_MS && brisk < model.FREQUENT_SLIDE_MS);
  assert.equal(model.frequentSlideDuration(160, -1500, width, 1), model.FREQUENT_SLIDE_MS);
  assert.equal(model.frequentSlideDuration(0, 0, 0, 1), model.FREQUENT_SLIDE_MS);
});

test('swipe release chooses slide+collapse, springBack, or instant under reduced motion', () => {
  const width = 400;
  const all = model.frequentSwipeActions(true, 'idle');
  assert.deepEqual(model.frequentSwipeRelease(160, 0, width, all, false), {
    kind: 'leave',
    outcome: 'add',
    direction: 1,
    slideMs: model.FREQUENT_SLIDE_MS,
    collapseMs: model.FREQUENT_COLLAPSE_MS,
  });
  assert.deepEqual(model.frequentSwipeRelease(-160, 0, width, all, false), {
    kind: 'leave',
    outcome: 'remove',
    direction: -1,
    slideMs: model.FREQUENT_SLIDE_MS,
    collapseMs: model.FREQUENT_COLLAPSE_MS,
  });
  assert.deepEqual(model.frequentSwipeRelease(160, 0, width, all, true), {
    kind: 'leave',
    outcome: 'add',
    direction: 1,
    slideMs: 0,
    collapseMs: 0,
  });
  assert.deepEqual(model.frequentSwipeRelease(-160, 0, width, all, true), {
    kind: 'leave',
    outcome: 'remove',
    direction: -1,
    slideMs: 0,
    collapseMs: 0,
  });
  assert.deepEqual(model.frequentSwipeRelease(80, 0, width, all, false), {kind: 'springBack'});
  assert.deepEqual(model.frequentSwipeRelease(80, 0, width, all, true), {kind: 'snapBack'});
  const inAnki = model.frequentSwipeActions(true, 'done');
  assert.deepEqual(model.frequentSwipeRelease(100, 2000, width, inAnki, false), {kind: 'springBack'});
  const noAnki = model.frequentSwipeActions(false, 'idle');
  assert.deepEqual(model.frequentSwipeRelease(300, 0, width, noAnki, false), {kind: 'springBack'});
});

test('row enter motion picks instant, newcomer fadeSlideUp, or rollback/undo expandSlideIn', () => {
  assert.deepEqual(model.frequentEnterMotion({kind: 'none'}, false), {kind: 'instant'});
  assert.deepEqual(model.frequentEnterMotion({kind: 'newcomer'}, false), {
    kind: 'fadeSlideUp',
    durationMs: model.FREQUENT_ENTER_MS,
  });
  assert.deepEqual(model.frequentEnterMotion({kind: 'rollback'}, false), {
    kind: 'expandSlideIn',
    direction: 1,
    expandMs: model.FREQUENT_COLLAPSE_MS,
    slideDelayMs: model.FREQUENT_REENTRY_DELAY_MS,
    slideMs: model.FREQUENT_REENTRY_SLIDE_MS,
  });
  assert.deepEqual(model.frequentEnterMotion({kind: 'undo', direction: -1}, false), {
    kind: 'expandSlideIn',
    direction: -1,
    expandMs: model.FREQUENT_COLLAPSE_MS,
    slideDelayMs: model.FREQUENT_REENTRY_DELAY_MS,
    slideMs: model.FREQUENT_REENTRY_SLIDE_MS,
  });
  assert.deepEqual(model.frequentEnterMotion({kind: 'undo', direction: 1}, false), {
    kind: 'expandSlideIn',
    direction: 1,
    expandMs: model.FREQUENT_COLLAPSE_MS,
    slideDelayMs: model.FREQUENT_REENTRY_DELAY_MS,
    slideMs: model.FREQUENT_REENTRY_SLIDE_MS,
  });
  assert.deepEqual(model.frequentEnterMotion({kind: 'newcomer'}, true), {kind: 'instant'});
  assert.deepEqual(model.frequentEnterMotion({kind: 'rollback'}, true), {kind: 'instant'});
  assert.deepEqual(model.frequentEnterMotion({kind: 'undo', direction: -1}, true), {kind: 'instant'});
});

test('optimistic removal, rollback restore, newcomer detection, and reload reconciliation', () => {
  const row = (id) => ({entry: {id}, count: 2});
  const initial = [1, 2, 3, 4, 5].map(row);
  const afterRemove = model.withoutFrequent(initial, 2);
  assert.deepEqual(afterRemove.map((r) => r.entry.id), [1, 3, 4, 5]);

  const afterRollback = model.restoreFrequent(afterRemove, row(2), 1);
  assert.deepEqual(afterRollback.map((r) => r.entry.id), [1, 2, 3, 4, 5]);

  const withReplacement = [1, 3, 4, 5, 6].map(row);
  assert.deepEqual(model.newcomerFrequentIds(afterRemove, withReplacement), [6]);

  const afterUndoTrimmed = model.restoreFrequent(withReplacement, row(2), 1, 5);
  assert.deepEqual(afterUndoTrimmed.map((r) => r.entry.id), [1, 2, 3, 4, 5]);

  const clamped = model.restoreFrequent([row(1)], row(9), 99, 5);
  assert.deepEqual(clamped.map((r) => r.entry.id), [1, 9]);

  const deduped = model.restoreFrequent([row(1), row(2), row(3)], row(2), 0, 5);
  assert.deepEqual(deduped.map((r) => r.entry.id), [2, 1, 3]);

  const staleReload = model.reconcileFrequentReload(initial, new Set([2]), []);
  assert.deepEqual(staleReload.map((r) => r.entry.id), [1, 3, 4, 5]);

  const staleBeforeUnhide = model.reconcileFrequentReload(withReplacement, new Set(), [{row: row(2), index: 1}]);
  assert.deepEqual(staleBeforeUnhide.map((r) => r.entry.id), [1, 2, 3, 4, 5]);
});
