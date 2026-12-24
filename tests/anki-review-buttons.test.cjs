const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const test = require('node:test');
const vm = require('node:vm');
const ts = require('typescript');

const root = path.resolve(__dirname, '..');

function loadTypeScript(relativePath, mockedRequire) {
  const source = fs.readFileSync(path.join(root, relativePath), 'utf8');
  const javascript = ts.transpileModule(source, {
    compilerOptions: {
      module: ts.ModuleKind.CommonJS,
      target: ts.ScriptTarget.ES2020,
      jsx: ts.JsxEmit.React,
      esModuleInterop: true,
    },
  }).outputText;
  const module = {exports: {}};
  const run = new vm.Script(`(function (require, module, exports) { ${javascript}\n})`, {
    filename: relativePath,
  }).runInThisContext();
  run(
    mockedRequire ??
      ((name) => {
        throw new Error(`Unexpected import: ${name}`);
      }),
    module,
    module.exports
  );
  return module.exports;
}

const reactStub = {
  createElement: () => null,
  forwardRef: (component) => component,
};
reactStub.default = reactStub;

const {ratingsFor} = loadTypeScript('src/rn/ui/review/review-ui.tsx', (name) => {
  if (name === 'react') return reactStub;
  if (name === 'react-native') {
    return {
      StyleSheet: {create: (styles) => styles},
      Text: 'Text',
      TextInput: 'TextInput',
      View: 'View',
      useWindowDimensions: () => ({width: 400, fontScale: 1}),
    };
  }
  if (name === 'react-native-reanimated') {
    return {
      default: {View: 'Animated.View'},
      cancelAnimation: () => {},
      Easing: {bezier: () => ({})},
      ReduceMotion: {},
      useAnimatedStyle: () => ({}),
      useReducedMotion: () => false,
      useSharedValue: (v) => ({value: v}),
      withRepeat: (v) => v,
      withSequence: (v) => v,
      withTiming: (v) => v,
    };
  }
  if (
    name === '../InkIcon' ||
    name === '../components' ||
    name === '../PressableScale' ||
    name === '../ScreenHeader' ||
    name === '../tokens' ||
    name === '../theme' ||
    name === '../home/HomeArtwork' ||
    name === './DeckThumbnail' ||
    name === './wanikani-cue'
  ) {
    return {spacing: {s: 8, m: 12, l: 16}, typeScale: {}};
  }
  throw new Error(`Unexpected import: ${name}`);
});

const {ratingSoundFor} = loadTypeScript('src/rn/ui/review/rating-sound.ts');

test('ratingsFor returns all four buttons in FOUR_BUTTONS mode for 4-button decks', () => {
  assert.deepEqual(ratingsFor(4, 'FOUR_BUTTONS'), [
    {name: 'Again', ease: 1},
    {name: 'Hard', ease: 2},
    {name: 'Good', ease: 3},
    {name: 'Easy', ease: 4},
  ]);
});

test('ratingsFor returns Again(1) and Good(3) in TWO_BUTTONS mode for 4-button decks', () => {
  assert.deepEqual(ratingsFor(4, 'TWO_BUTTONS'), [
    {name: 'Again', ease: 1},
    {name: 'Good', ease: 3},
  ]);
});

test('ratingsFor returns Again(1) and Good(2) in TWO_BUTTONS mode for 3-button decks', () => {
  assert.deepEqual(ratingsFor(3, 'TWO_BUTTONS'), [
    {name: 'Again', ease: 1},
    {name: 'Good', ease: 2},
  ]);
});

test('ratingsFor returns Again(1) and Good(2) in TWO_BUTTONS mode for 2-button decks', () => {
  assert.deepEqual(ratingsFor(2, 'TWO_BUTTONS'), [
    {name: 'Again', ease: 1},
    {name: 'Good', ease: 2},
  ]);
});

test('two-button mode on a four-button deck plays rateAgain and rateGood', () => {
  assert.equal(ratingSoundFor(1, 4), 'rateAgain');
  assert.equal(ratingSoundFor(3, 4), 'rateGood');
});
