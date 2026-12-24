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
  run(
    () => {
      throw new Error(`Unexpected import: ${relativePath}`);
    },
    module,
    module.exports,
  );
  return module.exports;
}

const {splitAnkiSenses} = loadTypeScript('src/rn/ui/reference/anki-senses.ts');
const {senseLines, capitaliseGloss} = loadTypeScript('src/rn/ui/search/meaningList.ts');

/** The rows the meaning section draws for a card's gloss text. */
const ankiRows = (text) => senseLines(splitAnkiSenses(text));

test('訓練 is one sense: a lead and three synonyms', () => {
  assert.deepEqual(ankiRows('training, drill, practice, discipline'), [
    ['training', 'drill', 'practice', 'discipline'],
  ]);
});

test('襲う is three senses, the first with five synonyms and bracketed commas intact', () => {
  const rows = ankiRows(
    'to attack, to assail, to make an assault, to strike, to hunt down; to succeed (someone in a post, role, etc.); to make a sudden visit',
  );
  assert.equal(rows.length, 3);
  assert.equal(rows[0].length, 5);
  assert.deepEqual(rows, [
    ['to attack', 'to assail', 'to make an assault', 'to strike', 'to hunt down'],
    ['to succeed (someone in a post, role, etc.)'],
    ['to make a sudden visit'],
  ]);
});

test('newline-separated custom notes keep bracketed commas and semicolons intact', () => {
  assert.deepEqual(
    ankiRows('first note (a, b; c), second note\n\n  third note [x, y]; fourth note  \r\n  ; '),
    [['first note (a, b; c)', 'second note'], ['third note [x, y]'], ['fourth note']],
  );
});

test('splitAnkiSenses splits on depth-0 semicolons and newlines while keeping bracketed semicolons intact', () => {
  assert.deepEqual(splitAnkiSenses('to scoop up (and remove; sand, earth, etc.)'), [
    'to scoop up (and remove; sand, earth, etc.)',
  ]);
  assert.deepEqual(splitAnkiSenses('meaning （note; detail）; second meaning [tag; sub]'), [
    'meaning （note; detail）',
    'second meaning [tag; sub]',
  ]);
});

test('returns an empty list for empty or whitespace-only input', () => {
  assert.deepEqual(ankiRows(''), []);
  assert.deepEqual(ankiRows('   \n  '), []);
  assert.deepEqual(splitAnkiSenses(''), []);
  assert.deepEqual(splitAnkiSenses('   \n  '), []);
});

test('capitaliseGloss uppercases only the first character', () => {
  assert.equal(capitaliseGloss('to attack, to assail'), 'To attack, to assail');
  assert.equal(capitaliseGloss(''), '');
});
