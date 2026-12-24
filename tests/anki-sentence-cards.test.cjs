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
  let timers = [];
  const module = {exports: {}};
  new vm.Script(`(function (require, module, exports, setTimeout) { ${javascript}\n})`, {
    filename: relativePath,
  }).runInThisContext()(mockedRequire, module, module.exports, (run) => {
    timers.push(run);
  });
  return {exports: module.exports, finishTimers: () => timers.splice(0).forEach((run) => run())};
}

const validation = loadTypeScript('src/rn/ui/settings/anki-validation.ts').exports;

test('NOTE_FIELDS, ANKI_FIELD_LABELS, and default templates support 6-field sentence cards', () => {
  assert.deepEqual(validation.NOTE_FIELDS, [
    'Expression',
    'Reading',
    'Meaning',
    'Sentence',
    'Image',
    'SentenceFront',
  ]);
  assert.equal(validation.ANKI_FIELD_LABELS.SENTENCE, 'Sentence');
  assert.equal(validation.ANKI_FIELD_LABELS.IMAGE, 'Image');
  assert.equal(
    validation.validationError({
      deckName: 'Gaten',
      tags: '',
      modelId: null,
      modelFields: [],
      fieldSources: [],
      front: validation.DEFAULT_FRONT,
      back: validation.DEFAULT_BACK,
      css: validation.DEFAULT_CSS,
    }),
    null,
  );
});

test('validMapping rejects IMAGE as first field but allows it in later positions', () => {
  const base = {
    deckName: 'Gaten',
    tags: '',
    modelId: 42,
    modelFields: ['First', 'Second', 'Third'],
    front: validation.DEFAULT_FRONT,
    back: validation.DEFAULT_BACK,
    css: validation.DEFAULT_CSS,
  };
  assert.equal(
    validation.validationError({
      ...base,
      fieldSources: ['IMAGE', 'EXPRESSION', 'MEANING'],
    }),
    'MAPPING',
  );
  assert.equal(
    validation.validationError({
      ...base,
      fieldSources: ['SENTENCE', 'EXPRESSION', 'IMAGE'],
    }),
    null,
  );
});

test('draftsEqual detects changes in cardStyle, imageMode, and reviewButtons', () => {
  const draft = {
    deckName: 'Gaten',
    tags: '',
    modelId: null,
    modelFields: [],
    fieldSources: [],
    front: validation.DEFAULT_FRONT,
    back: validation.DEFAULT_BACK,
    css: validation.DEFAULT_CSS,
    cardStyle: 'WORD',
    imageMode: 'NONE',
    reviewButtons: 'FOUR_BUTTONS',
  };
  assert.equal(validation.draftsEqual(draft, {...draft}), true);
  assert.equal(validation.draftsEqual(draft, {...draft, cardStyle: 'SENTENCE'}), false);
  assert.equal(validation.draftsEqual(draft, {...draft, imageMode: 'SPOTLIGHT'}), false);
  assert.equal(validation.draftsEqual(draft, {...draft, reviewButtons: 'TWO_BUTTONS'}), false);
});

function loadExportStore({
  cardStyle = 'WORD',
  imageMode = 'NONE',
  hasScreenshot = false,
} = {}) {
  const calls = {
    addNote: [],
    isDuplicate: [],
    removalPlan: [],
    removeNotes: [],
  };
  const bridge = {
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
      cardStyle,
      imageMode,
      reviewButtons: 'FOUR_BUTTONS',
      validationError: null,
    }),
    hasScreenshot: async () => hasScreenshot,
    isDuplicate: async (card) => {
      calls.isDuplicate.push(card);
      return false;
    },
    addNote: async (card) => {
      calls.addNote.push(card);
      return 'added';
    },
    removalPlan: async (card) => {
      calls.removalPlan.push(card);
      return {notes: [{noteId: 101, cardCount: 1}], decks: ['Gaten'], keptMatches: 0};
    },
    removeNotes: async (card, ids) => {
      calls.removeNotes.push({card, ids});
      return null;
    },
  };
  const loaded = loadTypeScript('src/rn/ui/search/useAnkiExport.ts', (name) => {
    if (name === 'react') return {useSyncExternalStore: () => undefined};
    if (name === './frequentLookups') return loadTypeScript('src/rn/ui/search/frequentLookups.ts').exports;
    if (name === '../../native/GatenAnki') return bridge;
    if (name === '../../native/GatenDict') {
      return {displayHeadword: (item) => item.headword || item.primary};
    }
    if (name === '../../native/GatenHaptics') return {play: async () => {}};
    throw new Error(`Unexpected import: ${name}`);
  });
  return {store: loaded.exports, finishTimers: loaded.finishTimers, calls};
}

const sampleEntry = {
  id: 1,
  primary: '食べる',
  kana: ['たべる'],
  glosses: ['to eat'],
  pos: ['Ichidan verb'],
};

test('formatSentenceHtml escapes HTML and highlights exact span or surface fallback', () => {
  const {store} = loadExportStore();
  assert.equal(store.formatSentenceHtml('   ', '食べる'), '');
  assert.equal(
    store.formatSentenceHtml('A&B <食べる> 食べる!', '食べる', 5, 8),
    'A&amp;B &lt;<b>食べる</b>&gt; 食べる!',
  );
  assert.equal(
    store.formatSentenceHtml('A&B <食べる> 食べる!', '食べる', 10, 13),
    'A&amp;B &lt;食べる&gt; <b>食べる</b>!',
  );
  assert.equal(
    store.formatSentenceHtml('昨日食べたよ', '食べた'),
    '昨日<b>食べた</b>よ',
  );
  assert.equal(
    store.formatSentenceHtml('別の<文>', '食べる'),
    '別の&lt;文&gt;',
  );
});

test('resolveEditedHighlight and sentenceHighlightSegments preserve trimmed highlight spans', () => {
  const {store} = loadExportStore();
  const initial = '今日、食べるし明日も食べる。';
  const edited = '明日も食べる。';
  const resolved = store.resolveEditedHighlight(edited, initial, '食べる', 10, 13);
  assert.deepEqual(resolved, {start: 3, end: 6, surface: '食べる'});
  assert.deepEqual(
    store.sentenceHighlightSegments(edited, resolved.surface, resolved.start, resolved.end),
    [
      {text: '明日も', bold: false},
      {text: '食べる', bold: true},
      {text: '。', bold: false},
    ],
  );
});

test('addToAnki applies saved sentence/image defaults and forces imageMode to none without screenshot', async () => {
  const withShot = loadExportStore({
    cardStyle: 'SENTENCE',
    imageMode: 'SPOTLIGHT',
    hasScreenshot: true,
  });
  const boxes = [{left: 10, top: 20, right: 200, bottom: 80}];
  await withShot.store.addToAnki(sampleEntry, {
    sentence: '毎日食べる',
    surface: '食べる',
    start: 2,
    end: 5,
    sentenceBoxes: boxes,
  });
  assert.equal(withShot.calls.addNote.length, 1);
  assert.equal(withShot.calls.addNote[0].sentence, '毎日<b>食べる</b>');
  assert.equal(withShot.calls.addNote[0].sentenceFront, true);
  assert.equal(withShot.calls.addNote[0].imageMode, 'spotlight');
  assert.deepEqual(withShot.calls.addNote[0].sentenceBoxes, boxes);

  const withoutShot = loadExportStore({
    cardStyle: 'SENTENCE',
    imageMode: 'SPOTLIGHT',
    hasScreenshot: false,
  });
  await withoutShot.store.addToAnki(sampleEntry, {sentence: '   '});
  assert.equal(withoutShot.calls.addNote[0].sentence, '');
  assert.equal(withoutShot.calls.addNote[0].sentenceFront, false);
  assert.equal(withoutShot.calls.addNote[0].imageMode, 'none');
});

test('addToAnki supports uri image override and passes sentence to duplicate/removal bridges', async () => {
  const {store, finishTimers, calls} = loadExportStore({cardStyle: 'WORD', imageMode: 'NONE'});
  const context = {
    sentence: 'りんごを食べた',
    surface: '食べた',
    start: 4,
    end: 7,
    cardStyle: 'SENTENCE',
    imageMode: 'uri',
    imageUri: 'content://media/external/images/1',
  };
  await store.prepareExport(sampleEntry, context);
  assert.equal(calls.isDuplicate[0].sentence, 'りんごを<b>食べた</b>');

  await store.addToAnki(sampleEntry, context);
  assert.equal(calls.addNote[0].imageMode, 'uri');
  assert.equal(calls.addNote[0].imageUri, 'content://media/external/images/1');
  assert.equal(calls.addNote[0].sentenceFront, true);

  finishTimers();
  await store.requestRemoval(sampleEntry, context);
  assert.equal(calls.removalPlan[0].sentence, 'りんごを<b>食べた</b>');
  await store.confirmRemoval(sampleEntry, context);
  assert.equal(calls.removeNotes[0].card.sentence, 'りんごを<b>食べた</b>');
});

test('answerFieldsFor handles 6-field Gaten cards cleanly', () => {
  const local = (file) => loadTypeScript(`src/rn/ui/review/${file}.ts`, () => ({})).exports;
  const {answerFieldsFor} = loadTypeScript('src/rn/ui/review/review-store.ts', (name) => {
    if (
      name === './wanikani-romaji' ||
      name === './wanikani-lesson-steps' ||
      name === './review-session' ||
      name === './meaning-match' ||
      name === './sentence-card'
    ) {
      return loadTypeScript(`src/rn/ui/review/${name.slice(2)}.ts`, (inner) => local(inner.slice(2))).exports;
    }
    if (name === '../../native/GatenAnki') return {};
    if (name === '../anki/useAnkiDecks') return {loadAnkiDecks: async () => {}, getAnkiDecks: () => ({})};
    if (name === '../support/support-moments') return {noteSupportMoment: () => {}};
    if (name === '../../native/GatenWaniKani') return {};
    if (name === '../analytics/useWaniKaniStats') return {};
    if (name === '../wanikani/useLookupProgressSync') return {};
    throw new Error(`Unexpected import: ${name}`);
  }).exports;

  const sixFieldNames = ['Expression', 'Reading', 'Meaning', 'Sentence', 'Image', 'SentenceFront'];
  const baseCard = {
    noteId: 1,
    modelId: 99,
    ord: 0,
    deckName: 'Gaten',
    question: '',
    answer: '',
    css: '',
    fieldNames: sixFieldNames,
    typedAnswer: false,
  };

  assert.deepEqual(
    answerFieldsFor({...baseCard, fields: ['食べる', 'たべる', 'to eat<br><small>v1</small>', '', '', '']}, null),
    {expression: '食べる', reading: 'たべる', meaning: 'to eat<br><small>v1</small>'},
  );
  assert.equal(
    answerFieldsFor(
      {...baseCard, fields: ['食べる', 'たべる', 'to eat', '毎日<b>食べる</b>', '', '1']},
      null,
    ),
    null,
  );
  assert.equal(
    answerFieldsFor(
      {...baseCard, fields: ['食べる', 'たべる', 'to eat', '', '<img src="gaten.jpg">', '']},
      null,
    ),
    null,
  );
  assert.deepEqual(
    answerFieldsFor(
      {
        ...baseCard,
        fieldNames: ['Expression', 'Reading', 'Meaning'],
        fields: ['猫', 'ねこ', 'cat'],
      },
      null,
    ),
    {expression: '猫', reading: 'ねこ', meaning: 'cat'},
  );
});

function loadCardDocument() {
  return loadTypeScript('src/rn/ui/review/card-document.ts', (name) => {
    if (name === '../tokens') {
      return loadTypeScript('src/rn/ui/tokens.ts', (inner) => {
        if (inner === 'react-native-reanimated') return {Easing: {bezier: () => ({})}};
        throw new Error(`Unexpected tokens import: ${inner}`);
      }).exports;
    }
    throw new Error(`Unexpected import: ${name}`);
  }).exports;
}

test('frontTypography keeps word cards at display size and scales sentence fronts dynamically', () => {
  const {frontTypography} = loadCardDocument();

  const shortWord = frontTypography('食べる', 336);
  assert.equal(shortWord.size, 40);
  assert.equal(shortWord.sentence, false);

  const longWord = frontTypography('ありがとうございます', 336);
  assert.equal(longWord.sentence, false);
  assert.ok(longWord.size < 40 && longWord.size >= 28);

  const shortSentence = frontTypography('<div class="sentence">毎日<b>食べる</b></div>', 336);
  assert.equal(shortSentence.size, 28);
  assert.equal(shortSentence.sentence, true);

  const mediumSentence = frontTypography(
    '<div class="sentence">昨日友達と一緒に駅前の新しいレストランで晩ご飯を<b>食べた</b>。</div>',
    336,
  );
  const longSentence = frontTypography(
    '<div class="sentence">雨が降っていたけれど、どうしてもあの本が読みたかったので傘をさして駅前の大きな本屋まで<b>歩いた</b>。</div>',
    336,
  );
  const veryLongSentence = frontTypography(
    '<div class="sentence">' + 'あ'.repeat(120) + '<b>食べる</b></div>',
    336,
  );

  assert.ok(mediumSentence.size < shortSentence.size);
  assert.ok(longSentence.size < mediumSentence.size);
  assert.equal(veryLongSentence.size, 15);
  assert.equal(mediumSentence.sentence, true);
  assert.equal(longSentence.sentence, true);

  const widerMedium = frontTypography(
    '<div class="sentence">昨日友達と一緒に駅前の新しいレストランで晩ご飯を<b>食べた</b>。</div>',
    520,
  );
  assert.ok(widerMedium.size >= mediumSentence.size);

  const multiLine = frontTypography(
    '<div class="sentence">おはよう。<br>今日はいい天気だね。<br>散歩に<b>行こう</b>。</div>',
    336,
  );
  assert.ok(multiLine.size < shortSentence.size);
});

test('measureVisibleText ignores ruby readings, media tags, and HTML markup', () => {
  const {measureVisibleText} = loadCardDocument();
  const withRubyAndMedia = measureVisibleText(
    '<div class="sentence"><ruby>毎日<rt>まいにち</rt></ruby><b><ruby>食<rt>た</rt></ruby>べる</b>[sound:a.mp3]</div>',
  );
  const plain = measureVisibleText('<div class="sentence">毎日<b>食べる</b></div>');
  assert.deepEqual(withRubyAndMedia, plain);
});

test('cardDocument underlines and bolds target words in sentence cards without breaking word cards', () => {
  const {cardDocument} = loadCardDocument();

  const sentenceDoc = cardDocument(
    '',
    '<div class="sentence">昨日友達と一緒に駅前の新しいレストランで晩ご飯を<b>食べた</b>。</div>',
    0,
    '#111111',
    '#ffffff',
    '#cccccc',
    true,
    336,
    '#4f46e5',
  );
  assert.match(sentenceDoc, /\.sentence b,\.sentence strong\{[^}]*text-decoration:underline/);
  assert.match(
    sentenceDoc,
    /#content \.sentence b,#content \.sentence strong,#content \.sentence b \*,#content \.sentence strong \*\{color:#4f46e5 !important;text-decoration-color:#4f46e5 !important\}/,
  );
  assert.match(sentenceDoc, /#content b,#content strong\{font-weight:700 !important\}/);
  assert.match(sentenceDoc, /#content,#content \*\{font-weight:400 !important\}/);
  assert.doesNotMatch(sentenceDoc, /font-size:40px/);

  const wordDoc = cardDocument(
    '',
    '食べる',
    0,
    '#111111',
    '#ffffff',
    '#cccccc',
    true,
    336,
    '#4f46e5',
  );
  assert.match(wordDoc, /#content\{text-align:center;font-size:40px;/);
  assert.match(wordDoc, /#content,#content \*\{font-weight:500 !important\}/);

  const answerDoc = cardDocument(
    '',
    '<div class="meaning">to eat</div><div class="sentence">毎日<b>食べる</b></div>',
    0,
    '#111111',
    '#ffffff',
    '#cccccc',
    false,
    336,
    '#4f46e5',
  );
  assert.match(answerDoc, /font-size:14px;/);
  assert.match(answerDoc, /\.sentence b,\.sentence strong\{[^}]*text-decoration:underline/);
  assert.match(answerDoc, /color:#4f46e5 !important/);
});

test('parseSentenceSegments parses target spans, line breaks, entities, and strips sound/marker', () => {
  const sentenceCard = loadTypeScript('src/rn/ui/review/sentence-card.ts').exports;

  assert.deepEqual(
    sentenceCard.parseSentenceSegments('少女が夢を見つけて<b>花開か</b>せるまでの珍道中。'),
    [
      {text: '少女が夢を見つけて', target: false},
      {text: '花開か', target: true},
      {text: 'せるまでの珍道中。', target: false},
    ],
  );

  assert.deepEqual(
    sentenceCard.parseSentenceSegments(
      '  A&amp;B &lt;<b>&quot;花&quot;</b>&gt; &#39;x&#39; &apos;y&apos; &nbsp; &#12354;&#x3044;  ',
    ),
    [
      {text: 'A&B <', target: false},
      {text: '"花"', target: true},
      {text: "> 'x' 'y'   あい", target: false},
    ],
  );

  assert.deepEqual(
    sentenceCard.parseSentenceSegments(
      '一行目<br>二行目<br/><b>三行目<br />四行目</b>[sound:a.mp3][anki:play:q:0]GRAYLINE_MARKER終わり',
    ),
    [
      {text: '一行目\n二行目\n', target: false},
      {text: '三行目\n四行目', target: true},
      {text: ' 終わり', target: false},
    ],
  );

  assert.equal(sentenceCard.parseSentenceSegments('<i>斜体</i>'), null);
  assert.equal(sentenceCard.parseSentenceSegments('<ruby>花<rt>はな</rt></ruby>'), null);
  assert.equal(sentenceCard.parseSentenceSegments('<b class="x">花</b>'), null);
  assert.equal(sentenceCard.parseSentenceSegments('<b>未閉鎖'), null);
  assert.equal(sentenceCard.parseSentenceSegments('余分</b>'), null);
  assert.equal(sentenceCard.parseSentenceSegments('{{c1::花}}'), null);
  assert.equal(sentenceCard.parseSentenceSegments('[sound:unclosed.mp3'), null);
  assert.equal(sentenceCard.parseSentenceSegments('  [sound:only.mp3] GRAYLINE_MARKER  '), null);
});

test('parseImageFilename extracts valid cached filenames and rejects unsafe or complex markup', () => {
  const sentenceCard = loadTypeScript('src/rn/ui/review/sentence-card.ts').exports;

  assert.deepEqual(sentenceCard.parseImageFilename(''), {ok: true, filename: null});
  assert.deepEqual(sentenceCard.parseImageFilename('   '), {ok: true, filename: null});
  assert.deepEqual(sentenceCard.parseImageFilename('<img src="shot.jpg">'), {
    ok: true,
    filename: 'shot.jpg',
  });
  assert.deepEqual(sentenceCard.parseImageFilename("<img alt='frame' src='a&amp;b.png' />"), {
    ok: true,
    filename: 'a&b.png',
  });

  assert.deepEqual(sentenceCard.parseImageFilename('<img src="../secret.jpg">'), {ok: false});
  assert.deepEqual(sentenceCard.parseImageFilename('<img src="sub/shot.jpg">'), {ok: false});
  assert.deepEqual(sentenceCard.parseImageFilename('<img src="sub\\shot.jpg">'), {ok: false});
  assert.deepEqual(sentenceCard.parseImageFilename('<img src="https://example.com/a.jpg">'), {ok: false});
  assert.deepEqual(sentenceCard.parseImageFilename('<img src="a.jpg"><img src="b.jpg">'), {ok: false});
  assert.deepEqual(sentenceCard.parseImageFilename('plain text'), {ok: false});
});

test('sentenceCardFor accepts Gaten 6-field sentence cards and returns null for ineligible cards', () => {
  const sentenceCard = loadTypeScript('src/rn/ui/review/sentence-card.ts').exports;
  const sixFields = ['Expression', 'Reading', 'Meaning', 'Sentence', 'Image', 'SentenceFront'];

  const valid = sentenceCard.sentenceCardFor(
    {
      fieldNames: sixFields,
      fields: [
        '花開く',
        'はなひらく',
        'to bloom<br><small>v5k</small>',
        '少女が夢を見つけて<b>花開か</b>せるまでの珍道中。',
        '<img src="frame.jpg">',
        '1',
      ],
    },
    null,
  );
  assert.deepEqual(valid, {
    segments: [
      {text: '少女が夢を見つけて', target: false},
      {text: '花開か', target: true},
      {text: 'せるまでの珍道中。', target: false},
    ],
    image: 'frame.jpg',
    expression: '花開く',
    reading: 'はなひらく',
    meaning: 'to bloom<br><small>v5k</small>',
  });

  const withoutReadingOrImage = sentenceCard.sentenceCardFor(
    {
      fieldNames: sixFields,
      fields: ['食べる', '', '', '毎日<b>食べる</b>', '', '1'],
    },
    {modelId: null},
  );
  assert.equal(withoutReadingOrImage.image, null);
  assert.equal(withoutReadingOrImage.expression, '食べる');

  assert.equal(
    sentenceCard.sentenceCardFor(
      {
        fieldNames: sixFields,
        fields: ['食べる', 'たべる', 'to eat', '毎日<b>食べる</b>', '', '1'],
      },
      {modelId: 42},
    ),
    null,
  );
  assert.equal(
    sentenceCard.sentenceCardFor(
      {
        fieldNames: sixFields,
        fields: ['食べる', 'たべる', 'to eat', '毎日<b>食べる</b>', '', ''],
      },
      null,
    ),
    null,
  );
  assert.equal(
    sentenceCard.sentenceCardFor(
      {
        fieldNames: sixFields,
        fields: ['食べる', 'たべる', 'to eat', '', '<img src="frame.jpg">', '1'],
      },
      null,
    ),
    null,
  );
  assert.equal(
    sentenceCard.sentenceCardFor(
      {
        fieldNames: sixFields,
        fields: ['', 'たべる', 'to eat', '毎日<b>食べる</b>', '', '1'],
      },
      null,
    ),
    null,
  );
  assert.equal(
    sentenceCard.sentenceCardFor(
      {
        fieldNames: ['Expression', 'Reading', 'Meaning', 'Sentence'],
        fields: ['食べる', 'たべる', 'to eat', '毎日<b>食べる</b>'],
      },
      null,
    ),
    null,
  );
  assert.equal(
    sentenceCard.sentenceCardFor(
      {
        fieldNames: sixFields,
        fields: ['食べる', 'たべる', '<div>to eat</div>', '毎日<b>食べる</b>', '', '1'],
      },
      null,
    ),
    null,
  );
  assert.equal(
    sentenceCard.sentenceCardFor(
      {
        fieldNames: sixFields,
        fields: ['食べる', 'たべる', 'to eat', '毎日<span>食べる</span>', '', '1'],
      },
      null,
    ),
    null,
  );
  assert.equal(
    sentenceCard.sentenceCardFor(
      {
        fieldNames: sixFields,
        fields: ['食べる', 'たべる', 'to eat', '毎日<b>食べる</b>', '<img src="a/b.jpg">', '1'],
      },
      null,
    ),
    null,
  );
});

test('kanjiSourceFor limits Gaten word cards to Expression and leaves arbitrary templates unchanged', () => {
  const sentenceCard = loadTypeScript('src/rn/ui/review/sentence-card.ts').exports;
  const sixFields = ['Expression', 'Reading', 'Meaning', 'Sentence', 'Image', 'SentenceFront'];

  assert.equal(
    sentenceCard.kanjiSourceFor(
      {
        fieldNames: sixFields,
        fields: ['食べる', 'たべる', 'to eat', '毎日<b>食べる</b>', '', ''],
      },
      null,
      {expression: '食べる'},
    ),
    '食べる',
  );

  assert.equal(
    sentenceCard.kanjiSourceFor(
      {
        fieldNames: sixFields,
        fields: ['食べる[sound:eat.mp3]', 'たべる', 'to eat', '毎日<b>食べる</b>', '<img src="a.jpg">', ''],
      },
      null,
      null,
    ),
    '食べる',
  );

  assert.equal(
    sentenceCard.kanjiSourceFor(
      {
        fieldNames: ['Expression', 'Reading', 'Meaning', 'Sentence'],
        fields: ['<b>猫</b>', 'ねこ', 'cat', '黒い猫がいる'],
      },
      null,
      null,
    ),
    '猫',
  );

  assert.equal(
    sentenceCard.kanjiSourceFor(
      {
        fieldNames: ['Front', 'Back'],
        fields: ['日本語', '勉強'],
      },
      null,
      null,
    ),
    '日本語\n勉強',
  );

  assert.equal(
    sentenceCard.kanjiSourceFor(
      {
        fieldNames: sixFields,
        fields: ['食べる', 'たべる', 'to eat', '毎日食べる', '', ''],
      },
      {modelId: 42},
      null,
    ),
    '食べる\nたべる\nto eat\n毎日食べる\n\n',
  );
});

test('sentenceImageDocument encodes the media URL and keeps the corners inside the page', () => {
  const {sentenceImageDocument} = loadCardDocument();

  const doc = sentenceImageDocument('shot 1&2.jpg', '#111111', 14);
  assert.match(doc, /https:\/\/media\.gaten\.invalid\/shot%201%262\.jpg/);
  assert.match(doc, /background-color:#111111 !important/);
  assert.match(doc, /border-radius:14px/);
  assert.match(doc, /maximum-scale=1/);
  assert.match(doc, /box-sizing:border-box/);
});

test('layoutSentenceLines splits Japanese units, keeps Latin runs whole, and honours forced breaks', () => {
  const sentenceCard = loadTypeScript('src/rn/ui/review/sentence-card.ts').exports;

  const lines = sentenceCard.layoutSentenceLines([
    {text: '少女が夢を', target: false},
    {text: '花開か', target: true},
    {text: 'せる。', target: false},
  ]);
  assert.equal(lines.length, 1);
  assert.deepEqual(lines[0], [
    [{text: '少', target: false, kanji: true}],
    [{text: '女', target: false, kanji: true}],
    [{text: 'が', target: false, kanji: false}],
    [{text: '夢', target: false, kanji: true}],
    [{text: 'を', target: false, kanji: false}],
    [{text: '花', target: true, kanji: true}],
    [{text: '開', target: true, kanji: true}],
    [{text: 'か', target: true, kanji: false}],
    [{text: 'せ', target: false, kanji: false}],
    [
      {text: 'る', target: false, kanji: false},
      {text: '。', target: false, kanji: false},
    ],
  ]);

  const multiLine = sentenceCard.layoutSentenceLines([
    {text: '一行目\nHello world 2026!', target: false},
    {text: '\n\n', target: false},
    {text: '終わり', target: true},
  ]);
  assert.equal(multiLine.length, 4);
  assert.deepEqual(
    multiLine[0].map((unit) => unit.map((p) => p.text).join('')),
    ['一', '行', '目'],
  );
  assert.deepEqual(multiLine[1], [
    [
      {text: 'Hello', target: false, kanji: false},
      {text: ' ', target: false, kanji: false},
    ],
    [
      {text: 'world', target: false, kanji: false},
      {text: ' ', target: false, kanji: false},
    ],
    [
      {text: '2026', target: false, kanji: false},
      {text: '!', target: false, kanji: false},
    ],
  ]);
  assert.deepEqual(multiLine[2], []);
  assert.deepEqual(multiLine[3], [
    [{text: '終', target: true, kanji: true}],
    [{text: 'わ', target: true, kanji: false}],
    [{text: 'り', target: true, kanji: false}],
  ]);
});

test('layoutSentenceLines enforces kinsoku while keeping every Japanese glyph in its own piece', () => {
  const sentenceCard = loadTypeScript('src/rn/ui/review/sentence-card.ts').exports;

  assert.deepEqual(
    sentenceCard.layoutSentenceLines([{text: '「花」を見て！', target: false}])[0],
    [
      [
        {text: '「', target: false, kanji: false},
        {text: '花', target: false, kanji: true},
        {text: '」', target: false, kanji: false},
      ],
      [{text: 'を', target: false, kanji: false}],
      [{text: '見', target: false, kanji: true}],
      [
        {text: 'て', target: false, kanji: false},
        {text: '！', target: false, kanji: false},
      ],
    ],
  );

  assert.deepEqual(
    sentenceCard.layoutSentenceLines([
      {text: '「', target: false},
      {text: '花開', target: true},
      {text: '」。', target: false},
    ])[0],
    [
      [
        {text: '「', target: false, kanji: false},
        {text: '花', target: true, kanji: true},
      ],
      [
        {text: '開', target: true, kanji: true},
        {text: '」', target: false, kanji: false},
        {text: '。', target: false, kanji: false},
      ],
    ],
  );

  assert.deepEqual(
    sentenceCard.layoutSentenceLines([{text: 'コーヒーとしゃしんを撮った…', target: false}])[0],
    [
      [
        {text: 'コ', target: false, kanji: false},
        {text: 'ー', target: false, kanji: false},
      ],
      [
        {text: 'ヒ', target: false, kanji: false},
        {text: 'ー', target: false, kanji: false},
      ],
      [{text: 'と', target: false, kanji: false}],
      [
        {text: 'し', target: false, kanji: false},
        {text: 'ゃ', target: false, kanji: false},
      ],
      [{text: 'し', target: false, kanji: false}],
      [{text: 'ん', target: false, kanji: false}],
      [{text: 'を', target: false, kanji: false}],
      [
        {text: '撮', target: false, kanji: true},
        {text: 'っ', target: false, kanji: false},
      ],
      [
        {text: 'た', target: false, kanji: false},
        {text: '…', target: false, kanji: false},
      ],
    ],
  );

  assert.deepEqual(
    sentenceCard.layoutSentenceLines([{text: 'いっしょ', target: false}])[0],
    [
      [
        {text: 'い', target: false, kanji: false},
        {text: 'っ', target: false, kanji: false},
      ],
      [
        {text: 'し', target: false, kanji: false},
        {text: 'ょ', target: false, kanji: false},
      ],
    ],
  );

  assert.deepEqual(
    sentenceCard.layoutSentenceLines([{text: 'か\u3099', target: false}])[0],
    [[{text: 'か\u3099', target: false, kanji: false}]],
  );

  assert.deepEqual(
    sentenceCard.layoutSentenceLines([{text: '『（花）』', target: false}])[0],
    [
      [
        {text: '『', target: false, kanji: false},
        {text: '（', target: false, kanji: false},
        {text: '花', target: false, kanji: true},
        {text: '）', target: false, kanji: false},
        {text: '』', target: false, kanji: false},
      ],
    ],
  );

  assert.deepEqual(
    sentenceCard.layoutSentenceLines([{text: '「」', target: false}])[0],
    [
      [
        {text: '「', target: false, kanji: false},
        {text: '」', target: false, kanji: false},
      ],
    ],
  );
});

test('mergeSentenceFurigana prioritizes target card reading and merges dictionary spans', () => {
  const sentenceCard = loadTypeScript('src/rn/ui/review/sentence-card.ts').exports;
  const segments = [
    {text: '少女が夢を見つけて', target: false},
    {text: '花開か', target: true},
    {text: 'せるまでの珍道中。', target: false},
  ];
  const merged = sentenceCard.mergeSentenceFurigana(segments, '花開く', 'はなひらく', [
    {start: 0, end: 2, reading: 'しょうじょ'},
    {start: 3, end: 4, reading: 'ゆめ'},
    {start: 5, end: 6, reading: 'み'},
    {start: 9, end: 11, reading: 'べつよみ'},
    {start: 17, end: 20, reading: 'ちんどうちゅう'},
  ]);
  assert.deepEqual(merged, [
    {start: 0, end: 2, reading: 'しょうじょ'},
    {start: 3, end: 4, reading: 'ゆめ'},
    {start: 5, end: 6, reading: 'み'},
    {start: 9, end: 11, reading: 'はなひら'},
    {start: 17, end: 20, reading: 'ちんどうちゅう'},
  ]);
});

test('layoutSentenceLinesWithFurigana groups ruby spans and preserves kinsoku and kanji pieces', () => {
  const sentenceCard = loadTypeScript('src/rn/ui/review/sentence-card.ts').exports;
  const segments = [
    {text: '「少女」が', target: false},
    {text: '花開か', target: true},
    {text: 'せる珍道中。', target: false},
  ];
  const spans = sentenceCard.mergeSentenceFurigana(segments, '花開く', 'はなひらく', [
    {start: 1, end: 3, reading: 'しょうじょ'},
    {start: 10, end: 13, reading: 'ちんどうちゅう'},
  ]);
  const lines = sentenceCard.layoutSentenceLinesWithFurigana(segments, spans);
  assert.equal(lines.length, 1);
  assert.deepEqual(lines[0][0], [
    {text: '「', target: false, kanji: false},
    {
      reading: 'しょうじょ',
      pieces: [
        {text: '少', target: false, kanji: true},
        {text: '女', target: false, kanji: true},
      ],
    },
    {text: '」', target: false, kanji: false},
  ]);
  assert.deepEqual(lines[0][2], [
    {
      reading: 'はなひら',
      pieces: [
        {text: '花', target: true, kanji: true},
        {text: '開', target: true, kanji: true},
      ],
    },
  ]);
  assert.deepEqual(lines[0][3], [{text: 'か', target: true, kanji: false}]);
  assert.deepEqual(lines[0][lines[0].length - 1], [
    {
      reading: 'ちんどうちゅう',
      pieces: [
        {text: '珍', target: false, kanji: true},
        {text: '道', target: false, kanji: true},
        {text: '中', target: false, kanji: true},
      ],
    },
    {text: '。', target: false, kanji: false},
  ]);
});

test('headwordPieces flags each Han character of a headword and leaves kana alone', () => {
  const {headwordPieces} = loadTypeScript('src/rn/ui/review/sentence-card.ts').exports;
  assert.deepEqual(
    JSON.parse(JSON.stringify(headwordPieces('人手不足'))),
    ['人', '手', '不', '足'].map((text) => ({text, kanji: true})),
  );
  assert.deepEqual(JSON.parse(JSON.stringify(headwordPieces('食べる'))), [
    {text: '食', kanji: true},
    {text: 'べ', kanji: false},
    {text: 'る', kanji: false},
  ]);
});

test('headwordRuns groups kana runs, splits lines, and isolates each kanji', () => {
  const {headwordRuns} = loadTypeScript('src/rn/ui/review/sentence-card.ts').exports;
  assert.deepEqual(JSON.parse(JSON.stringify(headwordRuns('ありがとう'))), [
    [{text: 'ありがとう', kanji: false}],
  ]);
  assert.deepEqual(JSON.parse(JSON.stringify(headwordRuns('食べる'))), [
    [
      {text: '食', kanji: true},
      {text: 'べる', kanji: false},
    ],
  ]);
  assert.deepEqual(JSON.parse(JSON.stringify(headwordRuns('人手不足'))), [
    ['人', '手', '不', '足'].map((text) => ({text, kanji: true})),
  ]);
  assert.deepEqual(JSON.parse(JSON.stringify(headwordRuns('上\n下'))), [
    [{text: '上', kanji: true}],
    [{text: '下', kanji: true}],
  ]);
});
