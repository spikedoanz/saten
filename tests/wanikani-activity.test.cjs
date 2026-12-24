/**
 * WaniKani's side of study activity: the ledger of reviews Gaten sent, drawn as a twelve-week series
 * where days before its first entry are unknown (never zero), and the Home streak that counts a day
 * when Anki or the ledger has activity.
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
  const run = new vm.Script(`(function (require, module, exports) { ${javascript}\n})`, {
    filename: relativePath,
  }).runInThisContext();
  run(mockedRequire, module, module.exports);
  return module.exports;
}

const model = loadTypeScript('src/rn/ui/analytics/model.ts');
const streak = loadTypeScript('src/rn/ui/home/streak.ts', (name) => {
  if (name === '../analytics/model') return model;
  throw new Error(`Unexpected import: ${name}`);
});

// Wednesday 2 Dec 2026, noon local time.
const now = new Date(2026, 11, 2, 12).getTime();
const key = (daysAgo) => model.localDateKey(new Date(2026, 11, 2 - daysAgo));
const ledger = (perDay, patch = {}) => ({
  total: perDay.reduce((n, d) => n + d.count, 0), perDay, truncatedThrough: null, dropped: 0, ...patch,
});

test('days before the first ledger entry are unknown, days after it with no review are zero', () => {
  // First review ten days ago; reviews today and four days ago.
  const answer = ledger([
    {date: key(10), count: 3}, {date: key(4), count: 12}, {date: key(0), count: 7},
  ]);
  const {activity, since} = model.ledgerActivity(answer, now, 84);
  assert.equal(since, key(10));
  assert.equal(activity.length, 84);
  const at = (daysAgo) => activity.find((day) => day.daysAgo === daysAgo).cards;
  assert.equal(at(0), 7);
  assert.equal(at(4), 12);
  assert.equal(at(2), 0, 'inside the ledger, no review is a zero');
  assert.equal(at(10), 3);
  assert.equal(at(11), null, 'before the first entry is unknown');
  assert.equal(at(83), null);
});

test('a ledger with nothing in it, or none at all, knows no day', () => {
  for (const empty of [null, ledger([])]) {
    const {activity, since} = model.ledgerActivity(empty, now, 84);
    assert.equal(since, null);
    assert.ok(activity.every((day) => day.cards == null));
  }
});

test('a ledger the cap has cut is complete only from the day after the cut', () => {
  const cut = new Date(2026, 11, 2 - 20, 15).getTime();
  const answer = ledger([{date: key(20), count: 1}, {date: key(5), count: 4}], {truncatedThrough: cut, dropped: 50});
  const {activity, since} = model.ledgerActivity(answer, now, 84);
  assert.equal(since, key(19));
  assert.equal(activity.find((d) => d.daysAgo === 20).cards, null, 'the cut day is partial, so unknown');
  assert.equal(activity.find((d) => d.daysAgo === 19).cards, 0);
});

test('the grid labels itself in reviews and keeps unknown cells apart from zeros', () => {
  const answer = ledger([{date: key(6), count: 2}, {date: key(0), count: 5}]);
  const grid = model.heatmap(model.ledgerActivity(answer, now, 84).activity, now, 'reviews');
  assert.equal(grid.unit, 'reviews');
  assert.equal(grid.partial, true, 'days before the first entry are unknown');
  assert.equal(grid.cards, 7);
  assert.equal(grid.activeDays, 2);
  const cells = grid.columns.flat().filter(Boolean);
  const today = cells.find((cell) => cell.daysAgo === 0);
  assert.equal(today.unit, 'reviews');
  assert.match(today.spoken, /5 reviews$/);
  const zero = cells.find((cell) => cell.daysAgo === 3);
  assert.equal(zero.level, 0);
  assert.match(zero.spoken, /No reviews$/);
  const unknown = cells.find((cell) => cell.daysAgo === 30);
  assert.equal(unknown.level, null);
  assert.match(unknown.spoken, /Activity unknown$/);
  // Anki's grid is unchanged: it still counts cards.
  assert.equal(model.heatmap([{daysAgo: 0, cards: 4}], now).columns.flat().find(Boolean).unit, 'cards');
});

// ----------------------------------------------------------------------------------------- streak

const days = (...counts) => counts; // today first

test('without a ledger the streak is exactly the Anki-only one', () => {
  const week = streak.makeStreak(days(2, 3, 0, 1, 1, 1, 1), null, now);
  assert.equal(week.status, 'ready');
  assert.equal(week.days, 2);
  assert.equal(week.includesWaniKani, false);
  // A null Anki day still makes the week unavailable, as before.
  assert.equal(streak.makeStreak(days(2, null, 1, 1, 1, 1, 1), null, now).status, 'unavailable');
});

test('a day Anki missed counts when the WaniKani ledger has reviews on it', () => {
  const answer = ledger([{date: key(6), count: 1}, {date: key(1), count: 9}]);
  const anki = days(4, 0, 2, 2, 2, 2, 2);
  assert.equal(streak.makeStreak(anki, null, now).days, 1);
  const week = streak.makeStreak(anki, answer, now);
  assert.equal(week.days, 7, 'yesterday is bridged by WaniKani');
  assert.equal(week.includesWaniKani, true);
  assert.equal(week.weekdays.find((d) => d.daysAgo === 1).active, true);
});

test('an Anki zero stands when the ledger is silent or does not reach back that far', () => {
  // The ledger starts today, so yesterday is unknown to it and Anki's zero stands.
  const answer = ledger([{date: key(0), count: 3}]);
  const week = streak.makeStreak(days(0, 0, 5, 5, 5, 5, 5), answer, now);
  assert.equal(week.days, 1);
  assert.equal(week.weekdays.find((d) => d.daysAgo === 1).active, false);
});

test('WaniKani alone can fill a day Anki could not answer, but a WaniKani zero cannot', () => {
  assert.equal(streak.combineDay(null, 6), 6);
  assert.equal(streak.combineDay(null, 0), null);
  assert.equal(streak.combineDay(null, null), null);
  assert.equal(streak.combineDay(0, 0), 0);
  assert.equal(streak.combineDay(0, null), 0);
  assert.equal(streak.combineDay(3, 4), 7);
  const answer = ledger([{date: key(2), count: 1}, {date: key(0), count: 1}]);
  const filled = streak.makeStreak(days(null, 5, null, 5, 5, 5, 5), answer, now);
  assert.equal(filled.status, 'ready', 'both Anki-less days are carried by WaniKani');
  assert.equal(filled.days, 7);
  // Only one of them is: the other stays unknown, so the week is still not answerable.
  const half = streak.makeStreak(days(null, 5, null, 5, 5, 5, 5), ledger([{date: key(2), count: 1}]), now);
  assert.equal(half.status, 'unavailable');
});

test('a streak the ledger carries today counts as running', () => {
  const answer = ledger([{date: key(0), count: 2}]);
  const week = streak.makeStreak(days(0, 3, 3, 0, 1, 1, 1), answer, now);
  assert.equal(week.days, 3);
  assert.equal(week.completedToday, 2);
});

test('Anki missing with WaniKani ledger activity yields a WaniKani-only streak > 0', () => {
  const answer = ledger([
    {date: key(2), count: 4},
    {date: key(1), count: 2},
    {date: key(0), count: 3},
  ]);
  const week = streak.resolveHomeStreak({
    ankiUnavailable: true,
    daily: null,
    dailyError: 'ANKI_NOT_INSTALLED',
    waniKaniConnected: true,
    waniKaniLoading: false,
    ledger: answer,
    now,
  });
  assert.equal(week.status, 'ready');
  assert.equal(week.days, 3);
  assert.equal(week.completedToday, 3);
  assert.equal(week.includesAnki, false);
  assert.equal(week.includesWaniKani, true);
  assert.equal(week.weekdays.find((d) => d.daysAgo === 0).active, true);
  assert.equal(week.weekdays.find((d) => d.daysAgo === 1).active, true);
  assert.match(streak.streakBannerLabel(week), /WaniKani reviews Gaten sent/);
  assert.doesNotMatch(streak.streakBannerLabel(week), /Anki study days/);
  assert.equal(streak.streakWeekdaySourcePrefix(week), 'WaniKani ');

  // Connected with empty ledger is still ready at 0 days (not unavailable).
  const emptyWeek = streak.resolveHomeStreak({
    ankiUnavailable: true,
    daily: null,
    dailyError: null,
    waniKaniConnected: true,
    waniKaniLoading: false,
    ledger: ledger([]),
    now,
  });
  assert.equal(emptyWeek.status, 'ready');
  assert.equal(emptyWeek.days, 0);
  assert.equal(emptyWeek.includesAnki, false);
  assert.equal(emptyWeek.includesWaniKani, true);
});

test('both Anki and WaniKani missing yields unavailable', () => {
  const week = streak.resolveHomeStreak({
    ankiUnavailable: true,
    daily: null,
    dailyError: 'AnkiDroid not installed',
    waniKaniConnected: false,
    waniKaniLoading: false,
    ledger: null,
    now,
  });
  assert.equal(week.status, 'unavailable');
  assert.equal(week.days, null);
  assert.equal(week.includesAnki, false);
  assert.equal(week.includesWaniKani, false);
  assert.match(streak.streakBannerLabel(week), /Connect Anki or WaniKani/);
});

test('both Anki and WaniKani present unions study days and names both sources', () => {
  const answer = ledger([{date: key(3), count: 1}, {date: key(1), count: 5}]);
  const week = streak.resolveHomeStreak({
    ankiUnavailable: false,
    daily: days(2, 0, 3, 0, 1, 1, 1),
    dailyError: null,
    waniKaniConnected: true,
    waniKaniLoading: false,
    ledger: answer,
    now,
  });
  assert.equal(week.status, 'ready');
  assert.equal(week.days, 7);
  assert.equal(week.includesAnki, true);
  assert.equal(week.includesWaniKani, true);
  assert.match(streak.streakBannerLabel(week), /Anki or the WaniKani reviews Gaten sent/);
  assert.equal(streak.streakWeekdaySourcePrefix(week), '');
});

test('Anki-only present ignores disconnected ledger and names only Anki', () => {
  const week = streak.resolveHomeStreak({
    ankiUnavailable: false,
    daily: days(1, 2, 0, 0, 0, 0, 0),
    dailyError: null,
    waniKaniConnected: false,
    waniKaniLoading: false,
    ledger: ledger([{date: key(2), count: 9}]),
    now,
  });
  assert.equal(week.status, 'ready');
  assert.equal(week.days, 2);
  assert.equal(week.includesAnki, true);
  assert.equal(week.includesWaniKani, false);
  assert.match(streak.streakBannerLabel(week), /Anki study days/);
  assert.equal(streak.streakWeekdaySourcePrefix(week), 'Anki ');
});
