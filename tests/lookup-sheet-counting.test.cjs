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

const {sheetCounting} = loadTypeScript('src/rn/ui/lookup/lookupCounting.ts');
const sheet = loadTypeScript('src/rn/native/GatenLookupSheet.ts', (name) =>
  name === 'react-native' ? {NativeModules: {GatenLookupSheet: {}}, DeviceEventEmitter: {}} : {},
);

const line = {searchedOrigin: null, picked: false, wordCount: 5};
const counted = {tally: 'sheet', remember: true};
const uncounted = {tally: null, remember: false};

test('the word the finger landed on counts when the sheet opens on it', () => {
  assert.deepEqual(sheetCounting({...line, selected: 0, touched: 0}), counted);
});

test('the other words in the tapped line never count on their own', () => {
  // A tap between words names none of them, so the tab the sheet opens on is only shown.
  assert.deepEqual(sheetCounting({...line, selected: 0, touched: -1}), uncounted);
  // A word that is merely present (not touched, not picked) is not a lookup.
  assert.deepEqual(sheetCounting({...line, selected: 3, touched: 0}), uncounted);
});

test('a tab the reader picks counts', () => {
  assert.deepEqual(sheetCounting({...line, picked: true, selected: 3, touched: 0}), counted);
  assert.deepEqual(sheetCounting({...line, picked: true, selected: 0, touched: -1}), counted);
});

test('a gesture that found exactly one word opened that word', () => {
  assert.deepEqual(
    sheetCounting({searchedOrigin: null, picked: false, wordCount: 1, selected: 0, touched: -1}),
    counted,
  );
});

test('a search pick counts as a search lookup, a reopened recent only moves up the recent list', () => {
  assert.deepEqual(sheetCounting({...line, searchedOrigin: 'search', selected: 0, touched: -1}), {
    tally: 'search',
    remember: true,
  });
  assert.deepEqual(sheetCounting({...line, searchedOrigin: 'recent', selected: 0, touched: 0}), {
    tally: null,
    remember: true,
  });
});

test('the sheet state carries the touched word, and none when native sends none', () => {
  assert.equal(sheet.parseState({mode: 'sheet', touched: 0}).touched, 0);
  assert.equal(sheet.parseState({mode: 'sheet'}).touched, -1);
  assert.equal(sheet.parseState({mode: 'sheet', touched: 'x'}).touched, -1);
});
