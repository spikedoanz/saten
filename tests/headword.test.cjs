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
  new vm.Script(`(function (require, module, exports) { ${javascript}\n})`, {
    filename: relativePath,
  }).runInThisContext()(mockedRequire, module, module.exports);
  return module.exports;
}

const dict = loadTypeScript('src/rn/native/GatenDict.ts', (name) => {
  if (name === 'react-native') return {NativeModules: {GatenDict: {}}};
  throw new Error(`Unexpected import: ${name}`);
});

const ankiExport = loadTypeScript('src/rn/ui/search/useAnkiExport.ts', (name) => {
  if (name === 'react') return {useSyncExternalStore: () => undefined};
  if (name === './frequentLookups') return loadTypeScript('src/rn/ui/search/frequentLookups.ts');
  if (name === '../../native/GatenAnki') {
    return {
      status: async () => 'ready',
      getPreferences: async () => ({
        deckName: 'Gaten',
        tags: '',
        modelId: null,
        modelFields: [],
        fieldSources: [],
        front: '',
        back: '',
        css: '',
        validationError: null,
      }),
      isDuplicate: async () => false,
    };
  }
  if (name === '../../native/GatenDict') return dict;
  if (name === '../../native/GatenHaptics') return {play: async () => {}};
  throw new Error(`Unexpected import: ${name}`);
});

test('displayHeadword prefers headword and falls back to primary', () => {
  assert.equal(dict.displayHeadword({primary: '閉まる', headword: '締まる'}), '締まる');
  assert.equal(dict.displayHeadword({primary: '閉まる'}), '閉まる');
  assert.equal(dict.displayHeadword({primary: '閉まる', headword: ''}), '閉まる');
});

test('buildAnkiCard exports displayed headword as expression and falls back to primary', () => {
  const selected = ankiExport.buildAnkiCard({
    id: 1436560,
    primary: '閉まる',
    headword: '締まる',
    kana: ['しまる'],
    glosses: ['to be shut'],
    pos: ['v5r'],
  });
  assert.equal(selected.expression, '締まる');
  assert.equal(selected.reading, 'しまる');

  const legacy = ankiExport.buildAnkiCard({
    id: 1436560,
    primary: '閉まる',
    kana: ['しまる'],
    glosses: ['to be shut'],
    pos: ['v5r'],
  });
  assert.equal(legacy.expression, '閉まる');
});

test('prepareExport checks Anki duplicate using the displayed headword expression', async () => {
  const checkedExpressions = [];
  const exportStore = loadTypeScript('src/rn/ui/search/useAnkiExport.ts', (name) => {
    if (name === 'react') return {useSyncExternalStore: () => undefined};
    if (name === './frequentLookups') return loadTypeScript('src/rn/ui/search/frequentLookups.ts');
    if (name === '../../native/GatenAnki') {
      return {
        status: async () => 'ready',
        getPreferences: async () => ({
          deckName: 'Gaten',
          tags: '',
          modelId: null,
          modelFields: [],
          fieldSources: [],
          front: '',
          back: '',
          css: '',
          validationError: null,
        }),
        isDuplicate: async (card) => {
          checkedExpressions.push(card.expression);
          return card.expression === '締まる';
        },
      };
    }
    if (name === '../../native/GatenDict') return dict;
    if (name === '../../native/GatenHaptics') return {play: async () => {}};
    throw new Error(`Unexpected import: ${name}`);
  });

  await exportStore.prepareExport({
    id: 1436560,
    primary: '閉まる',
    headword: '締まる',
    kana: ['しまる'],
    glosses: ['to be shut'],
    pos: ['v5r'],
  });

  assert.deepEqual(checkedExpressions, ['締まる']);
  assert.deepEqual(exportStore.exportStateFor(1436560), {kind: 'done', outcome: 'duplicate'});
});
