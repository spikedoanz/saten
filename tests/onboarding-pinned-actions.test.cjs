'use strict';

const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const test = require('node:test');

const root = path.resolve(__dirname, '..');
const source = fs.readFileSync(
  path.join(root, 'src/rn/ui/onboarding/OnboardingFlow.tsx'),
  'utf8',
);

const shellStart = source.indexOf('function OnboardingShell(');
const shellEnd = source.indexOf('type LookupState =', shellStart);
const shell = source.slice(shellStart, shellEnd);

test('StepActions is rendered once as a pinned footer outside ScrollView', () => {
  const scrollStart = shell.indexOf('<ScrollView');
  const scrollEnd = shell.indexOf('</ScrollView>');
  const keyboardEnd = shell.indexOf('</KeyboardAvoidingView>');
  const actionsMatches = [...shell.matchAll(/<StepActions\b/g)];

  assert.equal(actionsMatches.length, 1);
  const actionsPos = actionsMatches[0].index;
  assert.ok(scrollStart !== -1 && scrollEnd !== -1 && keyboardEnd !== -1);
  assert.ok(actionsPos > scrollEnd);
  assert.ok(actionsPos < keyboardEnd);
});

test('pinned footer keeps safe-area bottom inset and content column insets', () => {
  const scrollEnd = shell.indexOf('</ScrollView>');
  const keyboardEnd = shell.indexOf('</KeyboardAvoidingView>');
  const footer = shell.slice(scrollEnd, keyboardEnd);

  assert.match(footer, /CONTENT_COLUMN/);
  assert.match(footer, /paddingHorizontal:\s*inset/);
  assert.match(footer, /paddingBottom:\s*insets\.bottom\s*\+\s*spacing\.xl/);
});

test('ScrollView flexes above the footer and pads its bottom content', () => {
  const scrollStart = shell.indexOf('<ScrollView');
  const scrollEnd = shell.indexOf('</ScrollView>');
  const scroller = shell.slice(scrollStart, scrollEnd);

  assert.match(scroller, /style=\{\{flex:\s*1,\s*overflow:\s*"hidden"\}\}/);
  assert.match(scroller, /paddingBottom:\s*spacing\.xl/);
});
