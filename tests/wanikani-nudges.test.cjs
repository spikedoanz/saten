/**
 * Second-chance nudges: an answer that is right in the wrong place is refused with a reason, not
 * counted, and asked again. Pure helpers first, then the real store's refusal path.
 */
const test = require('node:test');
const {assert, loadTypeScript, item, until, openReviews, session} = require('./wanikani-session-harness.cjs');

const nudges = loadTypeScript('src/rn/ui/review/review-session.ts');
const cue = loadTypeScript('src/rn/ui/review/wanikani-cue.ts', () => ({}));

test('a reading typed on a meaning prompt is nudged, kana, katakana or romaji', () => {
  const yama = item(1);
  assert.equal(nudges.meaningNudge('やま', true, yama), "That's the reading. Type the meaning.");
  assert.equal(nudges.meaningNudge('ヤマ', true, yama), "That's the reading. Type the meaning.");
  assert.equal(nudges.meaningNudge('まや', true, yama), null);
  assert.equal(nudges.meaningNudge('yama', false, yama), null, 'unfinished conversion is not kana');
  assert.equal(nudges.meaningNudge('やま', true, item(2, {readings: []})), null);
});

test('the other reading type names the one that is wanted', () => {
  const yama = item(1); // kun'yomi wanted, on'yomi listed but not accepted
  assert.equal(nudges.readingTypeNudge('さん', yama), "We're looking for the kun'yomi");
  const hito = item(2, {readings: ['じん'], readingType: 'onyomi', otherReadings: [{reading: 'ひと', type: 'kunyomi'}]});
  assert.equal(nudges.readingTypeNudge('ひと', hito), "We're looking for the on'yomi");
  assert.equal(nudges.readingTypeNudge('じん', hito), null, 'an accepted answer is never nudged');
  assert.equal(nudges.readingTypeNudge('ぜんぜん', hito), null, 'an unknown reading is just wrong');
  const nanori = item(3, {readings: ['じん'], readingType: 'onyomi', otherReadings: [{reading: 'ひと', type: 'nanori'}]});
  assert.equal(nudges.readingTypeNudge('ひと', nanori), null, 'nanori has no nudge');
  const vocab = item(4, {type: 'vocabulary', otherReadings: [{reading: 'さん', type: 'onyomi'}]});
  assert.equal(nudges.readingTypeNudge('さん', vocab), null, 'only kanji are nudged');
  const sameType = item(5, {readings: ['やま'], readingType: 'kunyomi', otherReadings: [{reading: 'たけ', type: 'kunyomi'}]});
  assert.equal(nudges.readingTypeNudge('たけ', sameType), null, 'a same-type miss is a plain wrong answer');
});

test('typing the kanji itself on a reading prompt asks for kana', () => {
  assert.equal(nudges.readingEntryNudge('山', item(1)), 'Type the reading in kana.');
  assert.equal(nudges.readingEntryNudge(' 山 ', item(1)), 'Type the reading in kana.');
  assert.equal(nudges.readingEntryNudge('やま', item(1)), null);
  assert.equal(nudges.readingEntryNudge('山', item(2, {characters: null})), null);
});

test('a meaning prompt answered with the reading is refused without a count, and shakes', async () => {
  const store = await openReviews({reviewQueue: async () => ({status: 'available', items: [item(1)]})});
  const before = session(store);
  store.wkEntry('yama');
  store.wkCheck();
  const after = session(store);
  assert.equal(after.phase, 'answering');
  assert.equal(after.entryRefused, true);
  assert.equal(after.refusalText, "That's the reading. Type the meaning.");
  assert.equal(after.incorrectMeaning, 0);
  assert.equal(after.wrong[0].meaning, 0);
  assert.equal(cue.reviewCue({...before, entry: 'yama'}, after)?.tone, 'wrong', 'the refusal earns the wrong-answer cue');
  // The next keystroke clears the note; the real meaning is still accepted afterwards.
  store.wkEntry('mountain');
  assert.equal(session(store).entryRefused, false);
  assert.equal(session(store).refusalText, null);
  store.wkCheck();
  await until(() => session(store).phase === 'correct', 'right meaning');
});

test('a meaning that happens to match is judged, not nudged', async () => {
  const store = await openReviews({
    reviewQueue: async () => ({status: 'available', items: [item(1, {meanings: ['hon'], primaryMeaning: 'hon', readings: ['ほん']})]}),
  });
  store.wkEntry('hon');
  store.wkCheck();
  await until(() => session(store).phase === 'correct', 'matching meaning');
});

test('the wrong reading type is nudged after the native fold, and counted as nothing', async () => {
  // Two parts: meaning then reading (draw 0.9 keeps meaning first).
  const store = await openReviews({reviewQueue: async () => ({status: 'available', items: [item(1)]})});
  store.wkEntry('mountain');
  store.wkCheck();
  await until(() => session(store).phase === 'correct', 'meaning');
  store.wkContinue();
  assert.equal(session(store).part, 'reading');
  store.wkEntry('さん');
  store.wkCheck();
  await until(() => session(store).entryRefused, 'nudge');
  assert.equal(session(store).refusalText, "We're looking for the kun'yomi");
  assert.equal(session(store).incorrectReading, 0);
  assert.equal(session(store).phase, 'answering');
  store.wkEntry('山');
  store.wkCheck();
  assert.equal(session(store).refusalText, 'Type the reading in kana.');
  assert.equal(session(store).incorrectReading, 0);
  store.wkEntry('hello');
  store.wkCheck();
  assert.equal(session(store).refusalText, null, 'other refusals keep the plain message');
  assert.equal(session(store).entryRefused, true);
});

test('strict meaning tolerance and an unrelated wrong reading are unchanged', async () => {
  const store = await openReviews({reviewQueue: async () => ({status: 'available', items: [item(1, {meanings: ['mountain']})]})});
  store.wkEntry('mountian'); // transposition: two edits, refused as wrong
  store.wkCheck();
  await until(() => session(store).phase === 'reviewed', 'wrong stop');
  assert.equal(session(store).incorrectMeaning, 1);
});
