/**
 * Lesson batches from the account's size, the Apprentice pause, resuming a batch after the app was
 * closed, and the optional pronunciation autoplay: the real review store and hub model over mocked
 * bridges.
 */
const test = require('node:test');
const {assert, loadTypeScript, loadReviewStore, item, until} = require('./wanikani-session-harness.cjs');

const {deriveWaniKaniHub} = loadTypeScript('src/rn/ui/review/wanikani-hub-model.ts', (name) =>
  name === './review-store' ? {LESSON_BATCH_SIZE: 5} : {},
);

function lessonItem(id, patch = {}) {
  return {
    assignmentId: id + 1000, subjectId: id, type: 'vocabulary', characters: '語', level: 1,
    meanings: ['word'], primaryMeaning: 'word', readings: ['ご'], primaryReading: 'ご',
    meaningMnemonic: '', readingMnemonic: '', components: [], relatedWords: [], contextSentences: [],
    ...patch,
  };
}

function overview(patch = {}) {
  return {apprentice: 0, apprenticeLimit: 0, paused: false, batchSize: 5, saved: null, ...patch};
}

const stats = async () => ({
  status: 'available',
  snapshot: {dueNow: 0, lessonsNow: 9, nextReviewAt: null, fetchedAt: 0, forecast: []},
  cached: false, stale: false,
});

/** The store at its hub over the bridges the case gives it, with every save and clear recorded. */
async function openHub(wk) {
  const saves = [];
  let clears = 0;
  const loaded = loadReviewStore({
    isConfigured: async () => true,
    refreshStats: stats,
    readingAnswer: async (typed) => typed,
    getLearningPreferences: async () => ({dailyLimit: 15, learnedToday: 0}),
    lessonOverview: async () => overview(),
    saveLessonProgress: async (progress) => { saves.push(progress); return true; },
    clearLessonProgress: async () => { clears += 1; return true; },
    ...wk,
  });
  const store = loaded.reviewStore;
  store.openWaniKani();
  await until(
    () => store.getState().step.kind === 'wkHome' && !store.getState().busy
      && !store.getState().step.refreshing && store.getState().step.lessonOverview !== undefined,
    'hub',
  );
  return {store, saves, clears: () => clears, module: loaded};
}

const step = (store) => store.getState().step;

test('the batch is the size the queue answers, still capped by the daily budget', async () => {
  const items = Array.from({length: 9}, (_, i) => lessonItem(i + 1));
  const seenBudgets = [];
  const {store} = await openHub({
    lessonsQueue: async (budget) => { seenBudgets.push(budget); return {status: 'available', items, batchSize: 8}; },
  });
  store.startLessons();
  await until(() => step(store).kind === 'wkLesson', 'lesson batch');
  assert.equal(step(store).session.batch.length, 8);
  assert.equal(step(store).session.remaining, 1);
  assert.deepEqual(seenBudgets, [15], 'the daily budget is what the native side caps by');

  const capped = await openHub({
    getLearningPreferences: async () => ({dailyLimit: 15, learnedToday: 13}),
    lessonsQueue: async () => ({status: 'available', items, batchSize: 8}),
  });
  capped.store.startLessons();
  await until(() => step(capped.store).kind === 'wkLesson', 'capped batch');
  assert.equal(step(capped.store).session.batch.length, 2, 'two lessons are left of the day');

  const plain = await openHub({lessonsQueue: async () => ({status: 'available', items})});
  plain.store.startLessons();
  await until(() => step(plain.store).kind === 'wkLesson', 'default batch');
  assert.equal(step(plain.store).session.batch.length, 5, 'an unanswered size is WaniKani\'s default of five');
});

test('the batch place is kept on the device as it moves, and forgotten when the batch is done', async () => {
  const items = [lessonItem(1, {readings: []}), lessonItem(2, {readings: []})];
  const {store, saves, clears} = await openHub({
    lessonsQueue: async () => ({status: 'available', items, batchSize: 2}),
    startLesson: async () => ({status: 'started'}),
  });
  store.startLessons();
  await until(() => step(store).kind === 'wkLesson', 'lesson');
  await until(() => saves.length >= 1, 'first save');
  assert.deepEqual(saves[0].subjectIds, [1, 2]);
  assert.equal(saves[0].phase, 'teaching');
  const before = saves.length;
  store.lessonEntry('typed text');
  await Promise.resolve();
  assert.equal(saves.length, before, 'a keystroke is not a move, and typed text is never kept');
  store.lessonNext(); // meaning -> next subject (a lesson with only a meaning step)
  await until(() => saves.length > before, 'moved');
  assert.ok(saves.every((saved) => !('entry' in saved)));
  store.lessonNext();
  await until(() => step(store).session.phase === 'quizzing', 'quiz');
  await until(() => saves.at(-1).phase === 'quizzing', 'quiz saved');
  store.lessonEntry('word');
  store.lessonCheck();
  await until(() => saves.some((saved) => saved.startPending), 'start pending saved');
  await until(() => step(store).session.quizIndex === 1, 'advanced');
  store.lessonEntry('word');
  store.lessonCheck();
  await until(() => step(store).kind === 'wkHome', 'finished');
  assert.ok(clears() >= 1, 'a finished batch is cleared from the device');
});

test('a batch saved before the app was closed resumes from the live queue', async () => {
  const saved = {
    subjectIds: [1, 2, 3], phase: 'quizzing', teachIndex: 2, teachStep: 0, quizIndex: 1,
    part: 'reading', incorrectMeaning: 1, incorrectReading: 0, startPending: false,
  };
  const live = [lessonItem(1), lessonItem(3)];
  const {store, saves} = await openHub({
    lessonOverview: async () => overview({saved}),
    resumeLesson: async () => ({
      status: 'ready', items: live, remaining: 4,
      progress: {...saved, subjectIds: [1, 3], quizIndex: 1},
    }),
    lessonsQueue: async () => { throw new Error('a resume must not read a fresh batch'); },
  });
  const [lessons] = deriveWaniKaniHub(step(store), Date.now()).slice(1);
  assert.equal(lessons.subline, 'Resume lessons');
  assert.equal(lessons.tap, 'lessons');
  store.startLessons();
  await until(() => step(store).kind === 'wkLesson', 'resumed');
  const session = step(store).session;
  assert.deepEqual(session.batch.map((i) => i.subjectId), [1, 3]);
  assert.equal(session.phase, 'quizzing');
  assert.equal(session.quizIndex, 1);
  assert.equal(session.part, 'reading');
  assert.equal(session.remaining, 4);
  // teaching (1 step each: meaning + reading = 2) for two subjects, then subject 1's two quiz parts,
  // then subject 3's meaning part.
  assert.equal(session.doneParts, 4 + 2 + 1);
  await until(() => saves.length >= 1, 'revalidated place saved');
});

test('a pending start resumes as one that is sent again, not asked twice', async () => {
  const saved = {
    subjectIds: [1], phase: 'quizzing', teachIndex: 0, teachStep: 0, quizIndex: 0,
    part: 'reading', incorrectMeaning: 0, incorrectReading: 0, startPending: true,
  };
  const {module} = await openHub({});
  const restored = module.restoreLessonSession([lessonItem(1)], saved, 0);
  assert.equal(restored.phase, 'startFailed');
  assert.equal(restored.failure, null);
  assert.equal(restored.authRejected, false);
  const roundTrip = module.savedLessonOf(restored);
  assert.equal(roundTrip.startPending, true);
  assert.equal(roundTrip.phase, 'quizzing');
  // A stale record is clamped to what the batch holds.
  const clamped = module.restoreLessonSession([lessonItem(1)], {...saved, quizIndex: 9, startPending: false}, 0);
  assert.equal(clamped.quizIndex, 0);
});

test('a saved batch with nothing left waiting falls through to a fresh one', async () => {
  const saved = {
    subjectIds: [1], phase: 'teaching', teachIndex: 0, teachStep: 0, quizIndex: 0,
    part: 'meaning', incorrectMeaning: 0, incorrectReading: 0, startPending: false,
  };
  const {store, clears} = await openHub({
    lessonOverview: async () => overview({saved}),
    resumeLesson: async () => ({status: 'gone'}),
    lessonsQueue: async () => ({status: 'available', items: [lessonItem(7)], batchSize: 5}),
  });
  store.startLessons();
  await until(() => step(store).kind === 'wkLesson', 'fresh batch');
  assert.deepEqual(step(store).session.batch.map((i) => i.subjectId), [7]);
  assert.ok(clears() >= 1);
});

test('an unreachable queue keeps the saved batch and says so', async () => {
  const saved = {
    subjectIds: [1], phase: 'teaching', teachIndex: 0, teachStep: 0, quizIndex: 0,
    part: 'meaning', incorrectMeaning: 0, incorrectReading: 0, startPending: false,
  };
  const {store, clears} = await openHub({
    lessonOverview: async () => overview({saved}),
    resumeLesson: async () => ({status: 'failed', failure: 'OFFLINE'}),
  });
  store.startLessons();
  await until(() => step(store).lessonFailure?.failure === 'OFFLINE', 'failure shown');
  assert.equal(step(store).kind, 'wkHome');
  assert.equal(clears(), 0);
});

test('lessons paused by the Apprentice rule read honestly and never read the queue', async () => {
  const paused = overview({apprentice: 212, apprenticeLimit: 150, paused: true});
  const {store} = await openHub({
    lessonOverview: async () => paused,
    lessonsQueue: async () => { throw new Error('a paused row must not read the queue'); },
  });
  const [, lessons] = deriveWaniKaniHub(step(store), Date.now());
  assert.equal(lessons.subline, 'Lessons paused');
  assert.equal(lessons.extra, 'Apprentice 212 of 150 · lessons paused');
  assert.equal(lessons.tap, null);
  assert.equal(lessons.trailing, null);
  store.startLessons();
  await until(() => store.getState().step.pendingAction == null, 'tap settled');
  assert.equal(step(store).kind, 'wkHome');

  // Back under the limit, the row is the ordinary one again, sized by the account's batch.
  const open = deriveWaniKaniHub({...step(store), lessonOverview: overview({batchSize: 8})}, Date.now());
  assert.equal(open[1].subline, 'Next batch · 8 cards');
  const off = deriveWaniKaniHub({...step(store), lessonOverview: overview({apprentice: 500})}, Date.now());
  assert.notEqual(off[1].subline, 'Lessons paused', 'with the setting off nothing is ever paused');
});

test('autoplay says a word after a correct reading, only when it is on', async () => {
  const audios = [{url: 'https://files.wanikani.com/a', contentType: 'audio/mpeg', gender: 'female', pronunciation: 'やま'}];
  async function run(autoplay) {
    const played = [];
    const {store} = await openHub({
      reviewQueue: async () => ({status: 'available', items: [item(1, {type: 'vocabulary', meanings: ['mountain'], audios})]}),
      getLessonPreferences: async () => ({apprenticePause: 0, voice: 'female', autoplay}),
      playPronunciation: async (subjectId, reading, list) => { played.push({subjectId, reading, list}); return {status: 'playing'}; },
    });
    store.startReviews();
    await until(() => step(store).kind === 'wkReview' && !store.getState().busy, 'review');
    // Answer whichever part comes first, the reading when asked and the meaning otherwise.
    for (let guard = 0; guard < 4 && step(store).session.phase === 'answering'; guard += 1) {
      const reading = step(store).session.part === 'reading';
      store.wkEntry(reading ? 'やま' : 'mountain');
      store.wkCheck();
      await until(() => step(store).session.phase !== 'answering' && !store.getState().busy, 'judged');
      if (step(store).session.phase === 'correct' && reading) break;
      if (step(store).session.phase === 'correct') {
        store.wkContinue();
        await until(() => step(store).kind !== 'wkReview' || step(store).session.phase === 'answering', 'next prompt');
      }
    }
    return played;
  }
  const on = await run(true);
  assert.equal(on.length, 1);
  assert.equal(on[0].subjectId, 1);
  assert.equal(on[0].reading, 'やま');
  assert.equal(on[0].list.length, 1);
  assert.deepEqual(await run(false), []);
});
