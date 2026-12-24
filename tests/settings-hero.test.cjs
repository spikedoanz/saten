/**
 * Live captions and Screen lookup share one circular Start/Stop control, and the Gemini row's key
 * actions sit at the row's end: "Add key" with no key, a ⋮ (the shared row options menu) with one.
 */
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const test = require('node:test');

const root = path.resolve(__dirname, '..');
const read = (relativePath) => fs.readFileSync(path.join(root, relativePath), 'utf8');

test('both feature pages use the shared HeroToggleButton', () => {
  const captions = read('src/rn/ui/settings/CaptionSettingsScreen.tsx');
  const lookup = read('src/rn/ui/settings/LookupSettingsScreen.tsx');
  for (const screen of [captions, lookup]) {
    assert.match(screen, /import \{HeroToggleButton[^}]*\} from "\.\/HeroToggleButton"/);
    assert.match(screen, /<HeroToggleButton/);
  }
  assert.match(captions, /"Stop live captions" : "Start live captions"/);
  assert.match(lookup, /"Turn off lookup mode" : "Turn on lookup mode"/);
  // The old full-width button and the lookup switch row are gone.
  assert.doesNotMatch(captions, /label=\{isSessionActive \? "Stop live captions"/);
  assert.doesNotMatch(lookup, /title="Lookup mode"/);
});

test('the hero button is an accessible button with a busy state', () => {
  const hero = read('src/rn/ui/settings/HeroToggleButton.tsx');
  assert.match(hero, /accessibilityRole="button"/);
  assert.match(hero, /busy/);
  assert.match(hero, /useReducedMotion/);
  assert.match(hero, /<PressableScale/);
  assert.match(hero, /<StatusDot/);
});

test('the Gemini key actions are trailing row actions', () => {
  const captions = read('src/rn/ui/settings/CaptionSettingsScreen.tsx');
  assert.match(captions, /label="Add key"/);
  assert.match(captions, /<RowOptionsMenu/);
  assert.match(captions, /label: "Change key"/);
  assert.match(captions, /label: "Remove key",\s*destructive: true/);
  assert.doesNotMatch(captions, /label="Add API key"/);
});

test('Live captions offers only Standard and Gemini speech', () => {
  const bridge = read('src/rn/native/GatenCaptions.ts');
  assert.match(bridge, /export type SpeechMode = "standard" \| "gemini";/);
  assert.doesNotMatch(bridge, /downloadSpeechEngine|deleteSpeechPack|SpeechDownloadProgress/);
  const copy = read('src/rn/ui/captions-copy.ts');
  assert.doesNotMatch(copy, /ENHANCED|ReazonSpeech/);
});
