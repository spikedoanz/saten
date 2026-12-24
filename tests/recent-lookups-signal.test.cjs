const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const test = require('node:test');
const vm = require('node:vm');
const ts = require('typescript');

const root = path.resolve(__dirname, '..');

function loadGatenDict(native) {
  const relativePath = 'src/rn/native/GatenDict.ts';
  const javascript = ts.transpileModule(fs.readFileSync(path.join(root, relativePath), 'utf8'), {
    compilerOptions: {module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2020},
  }).outputText;
  const module = {exports: {}};
  new vm.Script(`(function (require, module, exports) { ${javascript}\n})`, {
    filename: relativePath,
  }).runInThisContext()(() => ({NativeModules: {GatenDict: native}}), module, module.exports);
  return module.exports;
}

test('listeners hear a lookup once it is saved, until they unsubscribe', async () => {
  let save;
  const dict = loadGatenDict({
    rememberLookup: () => new Promise((resolve) => { save = resolve; }),
  });
  let heard = 0;
  const unsubscribe = dict.onRecentLookupsChanged(() => heard++);

  const first = dict.rememberLookup({id: 1});
  assert.equal(heard, 0);
  save();
  await first;
  assert.equal(heard, 1);

  unsubscribe();
  const second = dict.rememberLookup({id: 2});
  save();
  await second;
  assert.equal(heard, 1);
});

test('a lookup that was not saved is not announced', async () => {
  const dict = loadGatenDict({
    rememberLookup: async () => { throw new Error('not saved'); },
  });
  let heard = 0;
  dict.onRecentLookupsChanged(() => heard++);
  await assert.rejects(dict.rememberLookup({id: 1}), /not saved/);
  assert.equal(heard, 0);
});
