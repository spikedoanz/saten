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
  const run = new vm.Script(`(function (require, module, exports) { ${javascript}\n})`, {
    filename: relativePath,
  }).runInThisContext();
  run((name) => {
    if (name === '../search/meaningList') {
      return loadTypeScript('src/rn/ui/search/meaningList.ts');
    }
    throw new Error(`Unexpected import: ${relativePath} -> ${name}`);
  }, module, module.exports);
  return module.exports;
}

const {
  kanjiMeaningCacheKey,
  extractWaniKaniKanjiMeaning,
  extractRtkKanjiMeaning,
  missingMeaningCharacters,
  selectCachedKanjiMeanings,
  kanjiPillAccessibilityLabel,
} = loadTypeScript('src/rn/ui/reference/kanji-meanings.ts');

test('extracts WaniKani kanji primaryMeaning and treats missing/restricted as cacheable null', () => {
  assert.deepEqual(
    extractWaniKaniKanjiMeaning({
      status: 'available',
      subject: {kind: 'kanji', primaryMeaning: '  Instruction  '},
    }),
    {meaning: 'Instruction', cacheable: true},
  );
  assert.deepEqual(
    extractWaniKaniKanjiMeaning({
      status: 'available',
      subject: {kind: 'radical', primaryMeaning: 'Say'},
    }),
    {meaning: null, cacheable: false},
  );
  assert.deepEqual(extractWaniKaniKanjiMeaning({status: 'noEntry'}), {
    meaning: null,
    cacheable: true,
  });
  assert.deepEqual(extractWaniKaniKanjiMeaning({status: 'restricted'}), {
    meaning: null,
    cacheable: true,
  });
  assert.deepEqual(extractWaniKaniKanjiMeaning({status: 'needsToken'}), {
    meaning: null,
    cacheable: false,
  });
  assert.deepEqual(extractWaniKaniKanjiMeaning({status: 'authRejected'}), {
    meaning: null,
    cacheable: false,
  });
});

test('extracts RTK keyword capitalising only the first letter and marks only available or notAvailable as cacheable', () => {
  assert.deepEqual(
    extractRtkKanjiMeaning({status: 'available', entry: {keyword: ' instruction '}}),
    {meaning: 'Instruction', cacheable: true},
  );
  assert.deepEqual(
    extractRtkKanjiMeaning({status: 'available', entry: {keyword: 'attack'}}),
    {meaning: 'Attack', cacheable: true},
  );
  assert.deepEqual(
    extractRtkKanjiMeaning({status: 'available', entry: {keyword: 'dog tag'}}),
    {meaning: 'Dog tag', cacheable: true},
  );
  assert.deepEqual(
    extractRtkKanjiMeaning({status: 'available', entry: {keyword: 'Big Dipper'}}),
    {meaning: 'Big Dipper', cacheable: true},
  );
  assert.deepEqual(
    extractRtkKanjiMeaning({status: 'available', entry: {keyword: 'I'}}),
    {meaning: 'I', cacheable: true},
  );
  assert.deepEqual(
    extractRtkKanjiMeaning({status: 'available', entry: {keyword: '   '}}),
    {meaning: null, cacheable: true},
  );
  assert.deepEqual(extractRtkKanjiMeaning({status: 'notAvailable'}), {
    meaning: null,
    cacheable: true,
  });
});

test('missingMeaningCharacters filters out cached and duplicate characters per source', () => {
  const cache = new Map([
    [kanjiMeaningCacheKey('wanikani', '訓'), 'Instruction'],
    [kanjiMeaningCacheKey('wanikani', '々'), null],
    [kanjiMeaningCacheKey('rtk', '練'), 'practice'],
  ]);
  assert.deepEqual(missingMeaningCharacters(['訓', '練', '々', '練'], 'wanikani', cache), ['練']);
  assert.deepEqual(missingMeaningCharacters(['訓', '練'], 'rtk', cache), ['訓']);
});

test('selectCachedKanjiMeanings returns only non-null meanings for the active source', () => {
  const cache = new Map([
    [kanjiMeaningCacheKey('wanikani', '訓'), 'Instruction'],
    [kanjiMeaningCacheKey('wanikani', '練'), 'Practice'],
    [kanjiMeaningCacheKey('wanikani', '々'), null],
    [kanjiMeaningCacheKey('rtk', '訓'), 'lesson'],
  ]);
  assert.deepEqual(
    Array.from(selectCachedKanjiMeanings(['訓', '練', '々'], 'wanikani', cache).entries()),
    [
      ['訓', 'Instruction'],
      ['練', 'Practice'],
    ],
  );
  assert.deepEqual(
    Array.from(selectCachedKanjiMeanings(['訓', '練'], 'rtk', cache).entries()),
    [['訓', 'lesson']],
  );
});

test('kanjiPillAccessibilityLabel includes meaning when known and falls back cleanly', () => {
  assert.equal(
    kanjiPillAccessibilityLabel('訓', 'Instruction'),
    '訓, Instruction, open kanji details',
  );
  const rtkAttack = extractRtkKanjiMeaning({status: 'available', entry: {keyword: 'attack'}});
  assert.equal(
    kanjiPillAccessibilityLabel('襲', rtkAttack.meaning),
    '襲, Attack, open kanji details',
  );
  const rtkDogTag = extractRtkKanjiMeaning({status: 'available', entry: {keyword: 'dog tag'}});
  assert.equal(
    kanjiPillAccessibilityLabel('札', rtkDogTag.meaning),
    '札, Dog tag, open kanji details',
  );
  assert.equal(kanjiPillAccessibilityLabel('訓', null), '訓, open kanji details');
  assert.equal(kanjiPillAccessibilityLabel('訓', ''), '訓, open kanji details');
});
