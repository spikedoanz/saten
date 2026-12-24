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
    compilerOptions: {
      module: ts.ModuleKind.CommonJS,
      target: ts.ScriptTarget.ES2020,
      jsx: ts.JsxEmit.React,
      esModuleInterop: true,
    },
  }).outputText;
  const module = {exports: {}};
  new vm.Script(`(function (require, module, exports) { ${javascript}\n})`, {
    filename: relativePath,
  }).runInThisContext()(mockedRequire, module, module.exports);
  return module.exports;
}

const reactStub = {
  createContext: (defaultValue) => ({defaultValue}),
  useContext: () => undefined,
  useSyncExternalStore: () => undefined,
  memo: (fn) => fn,
  useMemo: (fn) => fn(),
  useRef: (value) => ({current: value}),
};
reactStub.default = reactStub;

const searchStore = loadTypeScript('src/rn/ui/search/searchStore.ts', (name) => {
  if (name === 'react') return reactStub;
  if (name === '../../native/GatenDict') {
    return {
      isSearchable: async () => true,
      search: async () => [],
      recentSearches: async () => [],
      rememberSearch: async () => {},
    };
  }
  throw new Error(`Unexpected import: ${name}`);
});

const searchParts = loadTypeScript('src/rn/ui/search/searchParts.tsx', (name) => {
  if (name === 'react') return reactStub;
  if (name === 'react-native') {
    return {
      StyleSheet: {create: (styles) => styles, hairlineWidth: 1},
      Text: 'Text',
      TextInput: 'TextInput',
      View: 'View',
      useWindowDimensions: () => ({width: 400}),
    };
  }
  if (name === 'react-native-reanimated') {
    return {
      default: {View: 'Animated.View'},
      interpolateColor: () => '#000',
      useAnimatedStyle: () => ({}),
      useReducedMotion: () => false,
      useSharedValue: (v) => ({value: v}),
      withTiming: (v) => v,
    };
  }
  if (name === './searchStore') return searchStore;
  if (name === '../../native/GatenDict') return {displayHeadword: (hit) => hit.headword || hit.primary};
  if (name === '../wanikani/LookupProgressMark') return {ProgressPips: 'ProgressPips'};
  if (name === '../wanikani/lookupProgressModel') return {describeWithProgress: (s) => s, lookupRequests: () => [], requestKey: () => ''};
  if (name === '../wanikani/useLookupProgress') return {useLookupProgress: () => ({items: new Map()})};
  if (name === '../components') return {CommonChip: 'CommonChip', Icon: 'Icon', PressableCard: 'PressableCard'};
  if (name === '../InkIcon') return {InkIcon: 'InkIcon'};
  if (name === '../PressableScale') return {PressableScale: 'PressableScale'};
  if (name === '../Collapsible') return {Collapsible: 'Collapsible'};
  if (name === '../theme') return {useTheme: () => ({colors: {}})};
  if (name === '../tokens') return {CONTENT_COLUMN: {}, contentInsetFor: () => 22, PRESS_EASING_REANIMATED: {}, shape: {small: 14}, spacing: {xs: 4, s: 8, m: 12, l: 16, xl: 24, xxl: 32, contentInset: 22}, typeScale: {bodyMedium: {}}};
  if (name === './SearchArtwork') return {SearchArtwork: 'SearchArtwork'};
  if (name === './LookupRows') return {LookupWordRow: 'LookupWordRow'};
  throw new Error(`Unexpected import: ${name}`);
});

function hit(id, match, glosses = ['gloss'], matchedSense) {
  return {
    id,
    primary: `w${id}`,
    kanji: [`w${id}`],
    kana: [`k${id}`],
    glosses,
    pos: ['n'],
    common: true,
    match,
    form: 'q',
    matchedSense,
  };
}

test('normalizeQuery strips whitespace for Japanese and collapses whitespace for English', () => {
  assert.equal(searchStore.normalizeQuery('猫\u3000が'), '猫が');
  assert.equal(searchStore.normalizeQuery('  ice   cream  '), 'ice cream');
  assert.equal(searchStore.normalizeQuery('regret '), 'regret');
  assert.equal(searchStore.queryLimitFor('猫'), 32);
  assert.equal(searchStore.queryLimitFor('ice cream'), 48);
  const longEnglish = 'a'.repeat(55);
  assert.equal(searchStore.boundQuery(longEnglish).length, 48);
  const longJapanese = '猫'.repeat(40);
  assert.equal(searchStore.boundQuery(longJapanese).length, 32);
});

test('searchRows omits English header when only English hits exist', () => {
  const rows = searchParts.searchRows({
    searchActive: true,
    query: 'regret',
    queryLimited: false,
    status: 'results',
    hits: [hit(1, 'ENGLISH'), hit(2, 'ENGLISH')],
    hitsQuery: 'regret',
    error: null,
    generation: 1,
    recentSearches: [],
  });
  assert.deepEqual(
    rows.map((r) => (r.kind === 'header' ? `H:${r.label}` : r.kind === 'count' ? `C:${r.count}` : `hit:${r.hit.id}`)),
    ['C:2', 'hit:1', 'hit:2'],
  );
});

test('searchRows puts romaji and prefix first, then English meanings header', () => {
  const rows = searchParts.searchRows({
    searchActive: true,
    query: 'make',
    queryLimited: false,
    status: 'results',
    hits: [
      hit(1, 'EXACT'),
      hit(2, 'PREFIX'),
      hit(3, 'ENGLISH'),
    ],
    hitsQuery: 'make',
    error: null,
    generation: 1,
    recentSearches: [],
  });
  assert.deepEqual(
    rows.map((r) => (r.kind === 'header' ? `H:${r.label}` : r.kind === 'count' ? `C:${r.count}` : `hit:${r.hit.id}`)),
    ['C:3', 'hit:1', 'H:Words starting with make', 'hit:2', 'H:English meanings', 'hit:3'],
  );
});

test('orderedGlosses moves matchedSense to the front for ENGLISH hits', () => {
  const entry = hit(1, 'ENGLISH', ['to mourn', 'to be sorry, to regret', 'to repent'], 1);
  assert.deepEqual(
    searchParts.orderedGlosses(entry),
    ['to be sorry, to regret', 'to mourn', 'to repent'],
  );
  const jp = hit(2, 'EXACT', ['one', 'two'], 1);
  assert.deepEqual(searchParts.orderedGlosses(jp), ['one', 'two']);
});

test('splitGlossHighlight isolates matched English tokens without altering text', () => {
  const runs = searchParts.splitGlossHighlight('to be sorry, to regret; regrettable', 'regret');
  assert.equal(runs.map((r) => r.text).join(''), 'to be sorry, to regret; regrettable');
  assert.deepEqual(
    runs.filter((r) => r.matched).map((r) => r.text),
    ['regret', 'regret'],
  );
});
