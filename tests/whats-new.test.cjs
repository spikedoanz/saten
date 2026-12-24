/**
 * The "What's new" dialog appears once after an update and never on a fresh install. These tests pin
 * the decision rules, the notes lookup, and that the shell and the native module are wired to it.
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

function read(relativePath) {
  return fs.readFileSync(path.join(root, relativePath), 'utf8');
}

const whatsNew = loadTypeScript('src/rn/ui/whats-new.ts');
const NOTES = {highlights: ['one']};
const notes = (version) => (version === '2.0.0' ? NOTES : null);

test('an update with notes shows the dialog for the running version', () => {
  const decision = whatsNew.decideWhatsNew({current: '2.0.0', lastSeen: '1.0.0', setupDone: true, notes});
  assert.equal(decision.kind, 'show');
  assert.equal(decision.version, '2.0.0');
  assert.equal(decision.notes, NOTES);
});

test('the same version is never announced twice', () => {
  const decision = whatsNew.decideWhatsNew({current: '2.0.0', lastSeen: '2.0.0', setupDone: true, notes});
  assert.deepEqual({...decision}, {kind: 'none'});
});

test('a fresh install records the version silently, whether or not notes exist', () => {
  for (const current of ['2.0.0', '3.0.0']) {
    const decision = whatsNew.decideWhatsNew({current, lastSeen: null, setupDone: false, notes});
    assert.deepEqual({...decision}, {kind: 'record', version: current});
  }
});

test('an existing reader on the first build with the dialog counts as an update', () => {
  const decision = whatsNew.decideWhatsNew({current: '2.0.0', lastSeen: null, setupDone: true, notes});
  assert.equal(decision.kind, 'show');
});

test('an update with no notes records the version and stays silent', () => {
  const decision = whatsNew.decideWhatsNew({current: '3.0.0', lastSeen: '2.0.0', setupDone: true, notes});
  assert.deepEqual({...decision}, {kind: 'record', version: '3.0.0'});
});

test('an unreadable version does nothing', () => {
  const decision = whatsNew.decideWhatsNew({current: '', lastSeen: null, setupDone: true, notes});
  assert.deepEqual({...decision}, {kind: 'none'});
});

test('notesFor finds only exact version names and ignores inherited keys', () => {
  assert.equal(whatsNew.notesFor('toString'), null);
  assert.equal(whatsNew.notesFor('9.9.9'), null);
});

test('the build version has notes, so the dialog has something to say after an update', () => {
  const gradle = read('app/build.gradle.kts');
  const version = /versionName = "([^"]+)"/.exec(gradle)[1];
  const found = whatsNew.notesFor(version);
  assert.ok(found, `add a RELEASE_NOTES entry for ${version} or the dialog stays silent`);
  assert.ok(found.highlights.length > 0);
  for (const line of found.highlights) {
    assert.ok(line.trim().length > 0);
  }
});

test('the shell mounts the dialog and the bridge stores the last-seen version', () => {
  assert.match(read('src/rn/ui/AppShell.tsx'), /<WhatsNewDialog onboardingStep=\{onboardingStep\} \/>/);
  const kotlin = read('app/src/main/java/com/gaten/app/rn/GatenAppInfoModule.kt');
  assert.match(kotlin, /fun getLastSeenAppVersion\(/);
  assert.match(kotlin, /fun setLastSeenAppVersion\(/);
  const bridge = read('src/rn/native/GatenAppInfo.ts');
  assert.match(bridge, /export function getLastSeenAppVersion/);
  assert.match(bridge, /export function setLastSeenAppVersion/);
});
