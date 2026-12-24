/**
 * The lookup progress rules, against the real `lookupProgressModel` module: which group draws how many
 * pips, what draws nothing, what a screen reader is told, which text is worth asking the device about,
 * and when the kanji page says how old the local copy is. The module imports nothing.
 */
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const test = require('node:test');
const vm = require('node:vm');
const ts = require('typescript');

const root = path.resolve(__dirname, '..');

function loadTypeScript(relativePath) {
  const source = fs.readFileSync(path.join(root, relativePath), 'utf8');
  const javascript = ts.transpileModule(source, {
    compilerOptions: {module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2020},
  }).outputText;
  const module = {exports: {}};
  new vm.Script(`(function (require, module, exports) { ${javascript}\n})`, {filename: relativePath})
    .runInThisContext()(() => {
      throw new Error(`Unexpected import: ${relativePath}`);
    }, module, module.exports);
  return module.exports;
}

const m = loadTypeScript('src/rn/ui/wanikani/lookupProgressModel.ts');

test('the pips follow the Analytics SRS groups, strongest last', () => {
  assert.deepEqual(
    ['apprentice', 'guru', 'master', 'enlightened', 'burned'].map(m.filledPips),
    [1, 2, 3, 4, 5],
  );
  assert.deepEqual(Array.from(m.PIP_STRENGTHS), [0.2, 0.4, 0.6, 0.8, 1]);
  assert.equal(m.pipStrength(0, 3), 0.2);
  assert.equal(m.pipStrength(2, 3), 0.6);
  assert.equal(m.pipStrength(3, 3), 0, 'an unfilled pip has no strength');
});

test('a waiting lesson is outlines only; locked and unknown draw nothing', () => {
  assert.equal(m.filledPips('lesson'), 0);
  assert.equal(m.showsMark('lesson'), true);
  assert.equal(m.showsMark('locked'), false);
  assert.equal(m.showsMark('none'), false);
  assert.equal(m.showsMark('burned'), true);
});

test('every mark has words: the label never depends on colour', () => {
  assert.equal(m.progressLabel('guru'), 'Guru');
  assert.equal(m.progressLabel('lesson'), 'Lesson pending');
  assert.equal(m.markDescription('burned'), 'WaniKani: Burned');
  assert.equal(m.describeWithProgress('Open 猫', 'master'), 'Open 猫. WaniKani: Master');
  assert.equal(m.describeWithProgress('Open 猫', 'locked'), 'Open 猫');
  assert.equal(m.describeWithProgress('Open 猫', undefined), 'Open 猫');
});

test('only text with an ideograph is worth asking about', () => {
  assert.equal(m.hasIdeograph('食べる'), true);
  assert.equal(m.hasIdeograph('たべる'), false);
  assert.equal(m.hasIdeograph('neko'), false);
  assert.equal(m.hasIdeograph('𠮷'), true, 'a supplementary-plane kanji counts');
  assert.deepEqual(m.ideographsOf('食べ食物'), ['食', '物']);
  assert.deepEqual(m.lookupRequests('たべる', []), []);
  assert.deepEqual(m.lookupRequests('食べる', ['食']), [
    {kind: 'word', text: '食べる'},
    {kind: 'kanji', text: '食'},
  ]);
  assert.deepEqual(m.lookupRequests(null, ['物']), [{kind: 'kanji', text: '物'}]);
  assert.equal(m.requestKey({kind: 'kanji', text: '食'}), 'kanji:食');
});

test('a copy more than a day old is marked stale, and says when it is from', () => {
  const now = Date.UTC(2026, 11, 2, 12, 0, 0);
  assert.equal(m.isStale(null, now), false, 'never synced is not stale, it is absent');
  assert.equal(m.isStale(now - 23 * 3600 * 1000, now), false);
  assert.equal(m.isStale(now - 25 * 3600 * 1000, now), true);
  assert.equal(m.statusLine('guru', now - 3600 * 1000, now), 'WaniKani: Guru');
  const old = now - 48 * 3600 * 1000;
  const line = m.statusLine('guru', old, now);
  assert.match(line, /^WaniKani: Guru · as of \d{1,2} (Nov|Dec), \d\d:\d\d$/);
  assert.equal(m.statusLine('none', old, now), null, 'nothing honest to say for an untracked kanji');
  assert.equal(m.statusLine('locked', null, now), 'WaniKani: Locked');
});

test('syncer checks configured & toggle, enforces single-flight lock, and notifies listeners on success', async () => {
  const syncMod = (() => {
    const source = fs.readFileSync(path.join(root, 'src/rn/ui/wanikani/useLookupProgressSync.ts'), 'utf8');
    const js = ts.transpileModule(source, {
      compilerOptions: {module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2020},
    }).outputText;
    const mod = {exports: {}};
    new vm.Script(`(function (require, module, exports) { ${js}\n})`, {filename: 'useLookupProgressSync.ts'})
      .runInThisContext()((name) => {
        if (name === 'react') return {useEffect: () => {}};
        if (name === 'react-native') return {AppState: {addEventListener: () => ({remove() {}})}};
        if (name === '../../native/GatenWaniKani') return {};
        if (name === './lookupProgressEvents') return {notifyLookupProgressChanged: () => {}};
        throw new Error(`Unexpected import: ${name}`);
      }, mod, mod.exports);
    return mod.exports;
  })();

  let configured = false;
  let enabled = false;
  let syncCalls = 0;
  let notifications = 0;
  let resolveSync;

  const trigger = syncMod.createLookupProgressSyncer({
    isConfigured: async () => configured,
    getLookupProgressEnabled: async () => enabled,
    syncLookupProgress: (maxAgeMs) => {
      syncCalls += 1;
      assert.equal(maxAgeMs, syncMod.FOREGROUND_SYNC_MAX_AGE_MS);
      return new Promise((resolve) => { resolveSync = resolve; });
    },
    notifyChanged: () => { notifications += 1; },
  });

  // Disconnected: never calls syncLookupProgress.
  assert.equal(await trigger(), false);
  assert.equal(syncCalls, 0);

  // Connected, toggle off: never calls syncLookupProgress.
  configured = true;
  assert.equal(await trigger(), false);
  assert.equal(syncCalls, 0);

  // Connected, toggle on: concurrent calls share one in-flight sync.
  enabled = true;
  const first = trigger();
  const second = trigger();
  await new Promise((r) => setTimeout(r, 0));
  assert.equal(syncCalls, 1);
  resolveSync({outcome: 'SYNCED'});
  assert.deepEqual(await Promise.all([first, second]), [true, true]);
  assert.equal(notifications, 1);

  // Once settled, a subsequent trigger runs again.
  const third = trigger();
  await new Promise((r) => setTimeout(r, 0));
  assert.equal(syncCalls, 2);
  resolveSync({outcome: 'UP_TO_DATE'});
  assert.equal(await third, true);
  assert.equal(notifications, 2);
});

test('lookup progress sync is triggered on connect, review/lesson finish, and toggle-on — never from overlay', () => {
  let syncCalls = 0;
  const wk = {
    connect: async () => ({status: 'connected', maxLevelGranted: 60}),
    refreshStats: async () => ({
      status: 'available',
      snapshot: {
        dueNow: 0, availableLessons: 0, nextReviewAt: null, forecast: [],
        level: 1, maxLevelGranted: 60, stages: [], overallAccuracy: null,
        meaningAccuracy: null, readingAccuracy: null, levelProgressions: [],
      },
      stale: false,
    }),
    reviewLedger: async () => ({total: 0, perDay: [], truncatedThrough: null, dropped: 0}),
    reviewOutbox: async () => ({pending: 0, failed: 0, rejected: 0}),
    drainReviewOutbox: async () => ({sent: 0, pending: 0, failed: 0, rejected: 0}),
    lessonOverview: async () => null,
    getLearningPreferences: async () => ({dailyLimit: 10, learnedToday: 0}),
    readingAnswer: async (s) => s,
    submitReview: async () => ({status: 'submitted'}),
    startLesson: async () => ({status: 'started'}),
    clearLessonProgress: async () => true,
  };
  const {reviewStore} = (() => {
    const load = (rel, req) => {
      const src = fs.readFileSync(path.join(root, rel), 'utf8');
      const js = ts.transpileModule(src, {
        compilerOptions: {module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2020},
      }).outputText;
      const mod = {exports: {}};
      new vm.Script(`(function (require, module, exports) { ${js}\n})`, {filename: rel})
        .runInThisContext()(req, mod, mod.exports);
      return mod.exports;
    };
    const romaji = load('src/rn/ui/review/wanikani-romaji.ts', () => ({}));
    const lessonSteps = load('src/rn/ui/review/wanikani-lesson-steps.ts', () => ({}));
    const reviewSession = load('src/rn/ui/review/review-session.ts', () => ({}));
    const meaningMatch = load('src/rn/ui/review/meaning-match.ts', () => ({}));
    const sentenceCard = load('src/rn/ui/review/sentence-card.ts', () => ({}));
    return load('src/rn/ui/review/review-store.ts', (name) => {
      if (name === './wanikani-romaji') return romaji;
      if (name === './wanikani-lesson-steps') return lessonSteps;
      if (name === './review-session') return reviewSession;
      if (name === './meaning-match') return meaningMatch;
      if (name === './sentence-card') return sentenceCard;
      if (name === '../support/support-moments') return {noteSupportMoment: () => {}};
      if (name === '../../native/GatenAnki') return {};
      if (name === '../../native/GatenWaniKani') return wk;
      if (name === '../anki/useAnkiDecks') return {getAnkiDecks: () => ({}), loadAnkiDecks: async () => {}};
      if (name === '../analytics/useWaniKaniStats') {
        return {
          getWaniKaniStats: () => ({status: 'loading', retryAt: null, snapshot: null}),
          invalidateWaniKaniStats: () => {},
          loadWaniKaniStats: async () => {},
          resetWaniKaniStats: () => {},
        };
      }
      if (name === '../wanikani/useLookupProgressSync') {
        return {
          triggerLookupProgressSync: () => {
            syncCalls += 1;
            return Promise.resolve(true);
          },
        };
      }
      throw new Error(`Unexpected import: ${name}`);
    });
  })();

  // Connecting WaniKani through reviewStore triggers lookup progress sync.
  return reviewStore.connectWaniKani('tok-123').then((outcome) => {
    assert.deepEqual(outcome, {status: 'connected'});
    assert.equal(syncCalls, 1);

    // Settings & Onboarding trigger lookup progress sync at connect/recheck/toggle-on.
    const settings = fs.readFileSync(path.join(root, 'src/rn/ui/settings/WaniKaniSettingsScreen.tsx'), 'utf8');
    assert.equal(settings.split('triggerLookupProgressSync()').length - 1, 3);
    assert.match(settings, /setLookupProgressEnabled\(enabled\)[\s\S]*if \(stored\) \{\s*void triggerLookupProgressSync\(\);/);

    const onboarding = fs.readFileSync(path.join(root, 'src/rn/ui/onboarding/OnboardingFlow.tsx'), 'utf8');
    assert.match(onboarding, /GatenWaniKani\.connect\(token\)[\s\S]*triggerLookupProgressSync\(\)/);

    const storeSrc = fs.readFileSync(path.join(root, 'src/rn/ui/review/review-store.ts'), 'utf8');
    assert.match(storeSrc, /finishWaniKani[\s\S]*if \(sessionFinished\) \{\s*void triggerLookupProgressSync\(\);/);
    assert.match(storeSrc, /advanceLesson[\s\S]*void triggerLookupProgressSync\(\);/);

    // Accessibility overlay and passive read hook never import or trigger syncLookupProgress.
    const overlay = fs.readFileSync(path.join(root, 'src/rn/ui/lookup/LookupSheetApp.tsx'), 'utf8');
    assert.doesNotMatch(overlay, /useLookupProgressSync|syncLookupProgress/);
    const hook = fs.readFileSync(path.join(root, 'src/rn/ui/wanikani/useLookupProgress.ts'), 'utf8');
    assert.doesNotMatch(hook, /useLookupProgressSync|syncLookupProgress/);
  });
});

