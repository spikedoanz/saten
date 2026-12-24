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
  run(() => {
    throw new Error('Unexpected import');
  }, module, module.exports);
  return module.exports;
}

function read(relativePath) {
  return fs.readFileSync(path.join(root, relativePath), 'utf8');
}

const deleteConfirm = loadTypeScript('src/rn/ui/delete-model-confirm.ts');

test('formats delete action label with rounded megabytes when size is known', () => {
  assert.equal(deleteConfirm.deleteModelActionLabel(162_685_301), 'Delete (155 MB)');
  assert.equal(deleteConfirm.deleteModelActionLabel(76_833_688), 'Delete (73 MB)');
  assert.equal(deleteConfirm.deleteModelActionLabel(100_000), 'Delete (1 MB)');
  assert.equal(deleteConfirm.deleteModelActionLabel(0), 'Delete');
  assert.equal(deleteConfirm.deleteModelActionLabel(-5), 'Delete');
});

test('formats delete download menu label with rounded megabytes when size is known', () => {
  assert.equal(deleteConfirm.deleteModelDownloadLabel(162_685_301), 'Delete download (155 MB)');
  assert.equal(deleteConfirm.deleteModelDownloadLabel(76_833_688), 'Delete download (73 MB)');
  assert.equal(deleteConfirm.deleteModelDownloadLabel(100_000), 'Delete download (1 MB)');
  assert.equal(deleteConfirm.deleteModelDownloadLabel(0), 'Delete download');
  assert.equal(deleteConfirm.deleteModelDownloadLabel(-5), 'Delete download');
});

test('builds ocr confirmation copy with freed space and redownload note', () => {
  assert.deepEqual(deleteConfirm.deleteModelConfirmCopy('ocr', 76_833_688), {
    title: 'Delete Enhanced text recognition model?',
    body: 'Frees 73 MB. You can download it again later.',
    cancelLabel: 'Cancel',
    confirmLabel: 'Delete',
  });
  assert.deepEqual(deleteConfirm.deleteModelConfirmCopy('ocr', 0), {
    title: 'Delete Enhanced text recognition model?',
    body: 'You can download it again later.',
    cancelLabel: 'Cancel',
    confirmLabel: 'Delete',
  });
});

test('delete dialog uses DialogShell with Cancel before destructive Delete', () => {
  const dialog = read('src/rn/ui/DeleteModelConfirmDialog.tsx');
  assert.match(dialog, /<DialogShell/);
  assert.match(dialog, /onDismiss=\{onCancel\}/);
  const cancel = dialog.indexOf('label={copy.cancelLabel}');
  const confirm = dialog.indexOf('label={copy.confirmLabel}');
  assert.ok(cancel !== -1 && confirm !== -1);
  assert.ok(cancel < confirm);
  assert.match(dialog, /variant="text"[\s\S]*label=\{copy\.cancelLabel\}/);
  assert.match(dialog, /variant="destructive"[\s\S]*label=\{copy\.confirmLabel\}/);
});

test('the recognition screen wires DeleteModelConfirmDialog and its native delete bridge', () => {
  const captions = read('src/rn/ui/settings/CaptionSettingsScreen.tsx');
  const recognition = read('src/rn/ui/settings/RecognitionSettingsScreen.tsx');
  // Live captions no longer has a downloadable speech model to delete.
  assert.doesNotMatch(captions, /deleteSpeechPack/);
  assert.doesNotMatch(captions, /Alert\.alert/);
  assert.match(recognition, /<DeleteModelConfirmDialog/);
  assert.match(recognition, /GatenRecognition\.deleteOcrPack\(\)/);
  assert.doesNotMatch(recognition, /Alert\.alert/);
});
