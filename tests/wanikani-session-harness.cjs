/**
 * Shared harness for the review-session suites (nudges, wrap-up, session size): the real review store
 * over mocked bridges, with its real converter, meaning rule and session helpers. Not a test itself.
 */
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const ts = require('typescript');

const root = path.resolve(__dirname, '..');

function loadTypeScript(relativePath, mockedRequire = (name) => {
  throw new Error(`Unexpected import: ${name}`);
}) {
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

function loadReviewStore(wk = {}) {
  const missing = (name) => async () => {
    throw new Error(`Unexpected WaniKani call: ${String(name)}`);
  };
  const waniKani = new Proxy(wk, {
    get(target, name) {
      if (name in target) return target[name];
      if (name === 'getLearningPreferences') return async () => ({dailyLimit: 15, learnedToday: 0});
      // The on-device review outbox: an answer is queued, then drained in the background.
      if (name === 'lessonOverview') return async () => null;
      if (name === 'saveLessonProgress') return async () => true;
      if (name === 'clearLessonProgress') return async () => true;
      if (name === 'getLessonPreferences') return async () => ({apprenticePause: 0, voice: 'female', autoplay: false});
      if (name === 'playPronunciation') return async () => ({status: 'playing'});
      if (name === 'queueReview') return async () => ({status: 'queued'});
      if (name === 'drainReviewOutbox') return async () => ({status: 'idle', sent: 0, pending: 0, rejected: 0});
      if (name === 'reviewOutbox') return async () => ({pending: 0, authRejected: false, lastError: null, rejected: []});
      return missing(name);
    },
  });
  let stats = {status: 'loading', retryAt: null, snapshot: null};
  const analytics = {
    getWaniKaniStats: () => stats,
    invalidateWaniKaniStats: () => {},
    loadWaniKaniStats: async () => {
      const answer = await waniKani.refreshStats();
      stats = {
        status: 'ready', snapshot: answer.snapshot, stale: answer.stale,
        failure: null, message: null, retryAfterSeconds: null, retryAt: null,
      };
    },
    resetWaniKaniStats: () => {
      stats = {status: 'loading', retryAt: null, snapshot: null};
    },
  };
  const local = (file) => () => loadTypeScript(`src/rn/ui/review/${file}.ts`);
  return loadTypeScript('src/rn/ui/review/review-store.ts', (name) => {
    if (name === './wanikani-romaji') return local('wanikani-romaji')();
    if (name === './wanikani-lesson-steps') return local('wanikani-lesson-steps')();
    if (name === './review-session') return local('review-session')();
    if (name === './meaning-match') return local('meaning-match')();
    if (name === './sentence-card') return local('sentence-card')();
    if (name === '../support/support-moments') return {noteSupportMoment: () => {}};
    if (name === '../../native/GatenAnki') return {};
    if (name === '../../native/GatenWaniKani') return waniKani;
    if (name === '../anki/useAnkiDecks') return {getAnkiDecks: () => ({}), loadAnkiDecks: async () => {}};
    if (name === '../analytics/useWaniKaniStats') return analytics;
    if (name === '../wanikani/useLookupProgressSync') return {triggerLookupProgressSync: () => Promise.resolve(false)};
    throw new Error(`Unexpected import: ${name}`);
  });
}

function item(id, patch = {}) {
  return {
    subjectId: id, type: 'kanji', characters: '山', level: 1,
    meanings: ['mountain'], primaryMeaning: 'mountain',
    readings: ['やま'], primaryReading: 'やま',
    readingType: 'kunyomi', otherReadings: [{reading: 'さん', type: 'onyomi'}],
    meaningMnemonic: '', readingMnemonic: '', contextSentences: [],
    ...patch,
  };
}

function availableStats() {
  return {
    status: 'available',
    snapshot: {dueNow: 1, lessonsNow: 1, nextReviewAt: null, fetchedAt: 0, forecast: []},
    cached: false, stale: false,
  };
}

async function until(predicate, description) {
  for (let attempt = 0; attempt < 80; attempt += 1) {
    await Promise.resolve();
    if (predicate()) return;
  }
  assert.fail(`Timed out waiting for ${description}`);
}

/** The store at its first review prompt over the queue the case gives it. */
async function openReviews(wk, draw = () => 0.9) {
  const {reviewStore: store} = loadReviewStore({
    isConfigured: async () => true,
    refreshStats: async () => availableStats(),
    readingAnswer: async (typed) => typed,
    ...wk,
  });
  const real = Math.random;
  Math.random = draw; // 0.9 keeps every meaning first
  try {
    store.openWaniKani();
    await until(
      () => store.getState().step.kind === 'wkHome' && !store.getState().busy && !store.getState().step.refreshing,
      'hub'
    );
    store.startReviews();
    await until(() => store.getState().step.kind === 'wkReview' && !store.getState().busy, 'review queue');
  } finally {
    Math.random = real;
  }
  return store;
}

const session = (store) => store.getState().step.session;

module.exports = {assert, loadTypeScript, loadReviewStore, item, until, openReviews, session};
