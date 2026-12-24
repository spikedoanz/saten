/**
 * Gaten
 * Copyright (C) 2026 Anurag Raut
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

/**
 * The Add-to-Anki and Remove-from-Anki state machine; the add half is ported from SearchViewModel's export half: where one entry's
 * button is, the configuration the answer belongs to, and the celebration cue for a note that was
 * just written.
 *
 * The state lives outside any component — an add under way must survive the reader navigating
 * away from the word — and every guard is the ViewModel's: Busy always wins, an answer whose
 * configuration no longer holds reads as Idle again, and a done entry is never written twice
 * under the same configuration.
 */
import {useSyncExternalStore} from "react";
import * as GatenAnki from "../../native/GatenAnki";
import type {
  AnkiCardImageMode,
  AnkiCardInput,
  AnkiCardStyle,
  AnkiPreferencesResult,
  AnkiStatus,
  RemovalPlan,
} from "../../native/GatenAnki";
import type {SentenceBox} from "../../native/GatenLookupSheet";
import * as GatenHaptics from "../../native/GatenHaptics";
import {displayHeadword, type SearchResult} from "../../native/GatenDict";
import {notesAddedSince} from "./frequentLookups";

/** How long the "Added ✓" cue stays on the button after a note was written. */
export const CELEBRATION_MS = 1600;

/** How an export to AnkiDroid ended, for the button's final label. */
export type ExportOutcome = "added" | "duplicate";

/** Where the "Add to Anki" button of one entry is. */
export type ExportState =
  | {kind: "idle"}
  | {kind: "checking"}
  | {kind: "busy"}
  | {
      kind: "done";
      outcome: ExportOutcome;
      /** What removing it would delete, while the reader is being asked to confirm. */
      confirm?: RemovalPlan;
      /** Why the last removal failed; the word is still in Anki. */
      removeError?: string;
    }
  /** Reading what a removal would delete, or deleting it. */
  | {kind: "removing"; outcome: ExportOutcome}
  | {kind: "failed"; message: string};

/** Where one entry's export is, and the configuration the answer belongs to. */
export interface ExportProgress {
  state: ExportState;
  settings: AnkiPreferencesResult;
  status: AnkiStatus;
}

/** The part of a dictionary entry an Anki card is built from. */
export interface ExportEntry {
  id: number;
  primary: string;
  headword?: string;
  kana: string[];
  glosses: string[];
  pos: string[];
}

export interface AnkiExportState {
  ankiStatus: AnkiStatus;
  ankiSettings: AnkiPreferencesResult;
  exports: Record<number, ExportProgress>;
  /** The entry whose add just wrote a note; cleared after CELEBRATION_MS. */
  celebrating: number | null;
}

export interface ExportContext {
  sentence?: string;
  surface?: string;
  start?: number;
  end?: number;
  sentenceBoxes?: SentenceBox[];
  cropToSentence?: boolean;
  cardStyle?: AnkiCardStyle;
  imageMode?: AnkiCardImageMode;
  imageUri?: string;
}

export interface AnkiExport extends AnkiExportState {
  exportFor: (entryId: number) => ExportState;
  prepareExport: (entry: ExportEntry, context?: ExportContext) => Promise<void>;
  addToAnki: (entry: ExportEntry, context?: ExportContext) => Promise<void>;
  requestRemoval: (entry: ExportEntry, context?: ExportContext) => Promise<void>;
  confirmRemoval: (entry: ExportEntry, context?: ExportContext) => Promise<void>;
  cancelRemoval: (entryId: number) => void;
  undoAdd: (entry: ExportEntry, since: number, context?: ExportContext) => Promise<UndoAddResult>;
  refreshAnkiStatus: () => Promise<void>;
}

const EMPTY_SETTINGS: AnkiPreferencesResult = {
  deckName: "",
  tags: "",
  modelId: null,
  modelFields: [],
  fieldSources: [],
  front: "",
  back: "",
  css: "",
  cardStyle: "WORD",
  imageMode: "NONE",
  reviewButtons: "FOUR_BUTTONS",
  validationError: null,
};

let state: AnkiExportState = {
  ankiStatus: "notInstalled",
  ankiSettings: EMPTY_SETTINGS,
  exports: {},
  celebrating: null,
};

const listeners = new Set<() => void>();

function set(patch: Partial<AnkiExportState>) {
  state = {...state, ...patch};
  for (const listener of listeners) {
    listener();
  }
}

function setExport(entryId: number, progress: ExportProgress) {
  set({exports: {...state.exports, [entryId]: progress}});
}

export function subscribeAnkiExport(listener: () => void): () => void {
  listeners.add(listener);
  return () => {
    listeners.delete(listener);
  };
}

export function getAnkiExportState(): AnkiExportState {
  return state;
}

/**
 * Whether two saved configurations are the same one: the deck, note type, templates and mapping
 * the answer was made under. The validation verdict is derived, so it is not compared.
 */
function sameSettings(
  a: AnkiPreferencesResult,
  b: AnkiPreferencesResult,
): boolean {
  return (
    a.deckName === b.deckName &&
    a.tags === b.tags &&
    a.modelId === b.modelId &&
    a.front === b.front &&
    a.back === b.back &&
    a.css === b.css &&
    a.modelFields.length === b.modelFields.length &&
    a.modelFields.every((field, index) => field === b.modelFields[index]) &&
    a.fieldSources.length === b.fieldSources.length &&
    a.fieldSources.every((field, index) => field === b.fieldSources[index])
  );
}

/** An add or a removal under way: it wins over a changed configuration and over a second tap. */
function isWriting(exportState: ExportState): boolean {
  return exportState.kind === "busy" || exportState.kind === "removing";
}

/** Where the Add-to-Anki button of [entryId] is, under the configuration in force right now. */
export function exportStateFor(entryId: number): ExportState {
  const progress = state.exports[entryId];
  if (!progress) {
    return {kind: "idle"};
  }
  if (isWriting(progress.state)) {
    return progress.state;
  }
  const current =
    sameSettings(progress.settings, state.ankiSettings) &&
    progress.status === state.ankiStatus;
  return current ? progress.state : {kind: "idle"};
}

/** Where the entry's export really is, whatever configuration it was made under. */
function rawExportState(entryId: number): ExportState {
  return state.exports[entryId]?.state ?? {kind: "idle"};
}

/** The glosses a flashcard carries, over its parts of speech — AnkiCard.from's shape. */
const MAX_GLOSSES = 5;

function escapeHtml(text: string): string {
  return text
    .replace(/&/g, "&amp;")
    .replace(/</g, "&lt;")
    .replace(/>/g, "&gt;");
}

export function resolveHighlightSpan(
  sentence: string,
  surface?: string,
  start?: number,
  end?: number,
): {start: number; end: number} | null {
  if (sentence.trim().length === 0) return null;
  if (start != null && end != null && start >= 0 && end > start && end <= sentence.length) {
    if (sentence.slice(start, end).length > 0) {
      return {start, end};
    }
  }
  if (surface != null && surface.length > 0) {
    const idx = sentence.indexOf(surface);
    if (idx !== -1) {
      return {start: idx, end: idx + surface.length};
    }
  }
  return null;
}

export function resolveEditedHighlight(
  editedSentence: string,
  initialSentence?: string,
  surface?: string,
  initialStart?: number,
  initialEnd?: number,
): {start?: number; end?: number; surface?: string} {
  if (editedSentence.trim().length === 0) return {};
  if (
    initialSentence != null &&
    initialStart != null &&
    initialEnd != null &&
    initialStart >= 0 &&
    initialEnd > initialStart &&
    initialEnd <= initialSentence.length
  ) {
    const target = initialSentence.slice(initialStart, initialEnd);
    if (editedSentence === initialSentence) {
      return {start: initialStart, end: initialEnd, surface: target};
    }
    const offset = initialSentence.indexOf(editedSentence);
    if (offset !== -1) {
      const adjustedStart = initialStart - offset;
      const adjustedEnd = initialEnd - offset;
      if (
        adjustedStart >= 0 &&
        adjustedEnd <= editedSentence.length &&
        editedSentence.slice(adjustedStart, adjustedEnd) === target
      ) {
        return {start: adjustedStart, end: adjustedEnd, surface: target};
      }
    }
    const found = editedSentence.indexOf(target);
    if (found !== -1) {
      return {start: found, end: found + target.length, surface: target};
    }
  }
  return surface ? {surface} : {};
}

export function sentenceHighlightSegments(
  sentence: string,
  surface?: string,
  start?: number,
  end?: number,
): Array<{text: string; bold: boolean}> {
  if (sentence.trim().length === 0) return [];
  const span = resolveHighlightSpan(sentence, surface, start, end);
  if (span == null) return [{text: sentence, bold: false}];
  const segments: Array<{text: string; bold: boolean}> = [];
  if (span.start > 0) segments.push({text: sentence.slice(0, span.start), bold: false});
  segments.push({text: sentence.slice(span.start, span.end), bold: true});
  if (span.end < sentence.length) segments.push({text: sentence.slice(span.end), bold: false});
  return segments;
}

export function formatSentenceHtml(
  sentence: string,
  surface?: string,
  start?: number,
  end?: number,
): string {
  if (sentence.trim().length === 0) return "";
  const span = resolveHighlightSpan(sentence, surface, start, end);
  if (span == null) return escapeHtml(sentence);
  return (
    escapeHtml(sentence.slice(0, span.start)) +
    "<b>" +
    escapeHtml(sentence.slice(span.start, span.end)) +
    "</b>" +
    escapeHtml(sentence.slice(span.end))
  );
}

export function buildAnkiCard(
  entry: ExportEntry,
  context?: ExportContext,
  settings?: AnkiPreferencesResult,
): AnkiCardInput {
  const glosses = escapeHtml(entry.glosses.slice(0, MAX_GLOSSES).join("; "));
  const pos = escapeHtml(entry.pos.join(", "));
  const meaning =
    pos.length === 0
      ? glosses
      : glosses.length === 0
        ? `<small>${pos}</small>`
        : `${glosses}<br><small>${pos}</small>`;
  const headword = displayHeadword(entry);
  const rawSentence = context?.sentence ?? "";
  const formattedSentence =
    rawSentence.trim().length > 0
      ? formatSentenceHtml(
          rawSentence,
          context?.surface ?? headword,
          context?.start,
          context?.end,
        )
      : "";
  const effectiveStyle = context?.cardStyle ?? settings?.cardStyle ?? "WORD";
  const sentenceFront = effectiveStyle === "SENTENCE" && formattedSentence.length > 0;
  const imageMode: AnkiCardImageMode =
    context?.imageMode ??
    (((settings?.imageMode ?? "NONE").toLowerCase()) as AnkiCardImageMode);
  const card: AnkiCardInput = {
    expression: escapeHtml(headword),
    reading: escapeHtml(entry.kana[0] ?? ""),
    meaning,
    sentence: formattedSentence,
    sentenceFront,
    imageMode,
  };
  if (context?.sentenceBoxes && context.sentenceBoxes.length > 0) {
    card.sentenceBoxes = context.sentenceBoxes;
  }
  if (context?.cropToSentence !== undefined) {
    card.cropToSentence = context.cropToSentence;
  }
  if (imageMode === "uri" && context?.imageUri) {
    card.imageUri = context.imageUri;
  }
  return card;
}

async function resolveAddCard(
  entry: ExportEntry,
  context: ExportContext | undefined,
  settings: AnkiPreferencesResult,
): Promise<AnkiCardInput> {
  const card = buildAnkiCard(entry, context, settings);
  if (card.imageMode === "uri") {
    return card.imageUri ? card : {...card, imageMode: "none"};
  }
  if (card.imageMode === "spotlight" || card.imageMode === "full") {
    const available =
      typeof GatenAnki.hasScreenshot === "function"
        ? await GatenAnki.hasScreenshot().catch(() => false)
        : false;
    return available ? card : {...card, imageMode: "none"};
  }
  return {...card, imageMode: "none"};
}

async function readConfig(): Promise<{
  status: AnkiStatus;
  settings: AnkiPreferencesResult;
}> {
  const [status, settings] = await Promise.all([
    GatenAnki.status(),
    GatenAnki.getPreferences(),
  ]);
  return {status, settings};
}

/**
 * Reads whether AnkiDroid can be written to, and — when it can — whether [entry] is already in
 * the configured deck, so the button opens saying so. An export in flight is left alone.
 */
export async function prepareExport(entry: ExportEntry, context?: ExportContext): Promise<void> {
  const {status, settings} = await readConfig();
  set({ankiStatus: status, ankiSettings: settings});
  if (status !== "ready") {
    return;
  }
  const filtered = exportStateFor(entry.id);
  if (filtered.kind === "checking" || isWriting(rawExportState(entry.id))) {
    return;
  }
  const attempt: ExportProgress = {
    state: {kind: "checking"},
    settings,
    status,
  };
  setExport(entry.id, attempt);
  let duplicate = false;
  try {
    duplicate = await GatenAnki.isDuplicate(buildAnkiCard(entry, context, settings));
  } catch {
    duplicate = false;
  }
  if (state.exports[entry.id] !== attempt) {
    return;
  }
  setExport(entry.id, {
    state: duplicate
      ? {kind: "done", outcome: "duplicate"}
      : {kind: "idle"},
    settings,
    status,
  });
}

function messageOf(error: unknown): string {
  return error instanceof Error && error.message ? error.message : String(error);
}

/**
 * Adds [entry] to the deck the Anki settings name. The whole attempt runs against the store, so
 * it finishes — and its result is kept, keyed by the entry — however the reader moves on. A note
 * already in the deck is not written twice under the configuration in force.
 */
export async function addToAnki(entry: ExportEntry, context?: ExportContext): Promise<void> {
  if (isWriting(rawExportState(entry.id))) {
    return;
  }
  const {status, settings} = await readConfig();
  set({ankiStatus: status, ankiSettings: settings});
  if (exportStateFor(entry.id).kind === "done") {
    return;
  }
  const attempt: ExportProgress = {state: {kind: "busy"}, settings, status};
  setExport(entry.id, attempt);
  let next: ExportState;
  try {
    const card = await resolveAddCard(entry, context, settings);
    const result = await GatenAnki.addNote(card);
    next =
      result === "added"
        ? {kind: "done", outcome: "added"}
        : {kind: "done", outcome: "duplicate"};
  } catch (error) {
    next = {kind: "failed", message: messageOf(error)};
  }
  // Re-read, so that a configuration changed mid-flight is what the button is judged against.
  const refreshed = await readConfig();
  set({ankiStatus: refreshed.status, ankiSettings: refreshed.settings});
  if (state.exports[entry.id] !== attempt) {
    return;
  }
  setExport(entry.id, {state: next, settings, status});
  // The celebration fires only on the transition writing → added; duplicates stay silent.
  if (next.kind === "done" && next.outcome === "added") {
    celebrate(entry.id);
  }
}

/**
 * Runs one removal step against the store, under the same guards as an add: the entry reads as
 * removing at once, so a second tap does nothing; the result is dropped if something else has
 * taken the entry over; and it is judged against the configuration in force when it lands.
 */
async function runRemoval(
  entryId: number,
  outcome: ExportOutcome,
  step: () => Promise<ExportState>,
): Promise<void> {
  const {settings, status} = state.exports[entryId];
  const attempt: ExportProgress = {
    state: {kind: "removing", outcome},
    settings,
    status,
  };
  setExport(entryId, attempt);
  let next: ExportState;
  try {
    next = await step();
  } catch (error) {
    next = {kind: "done", outcome, removeError: messageOf(error)};
  }
  try {
    await refreshAnkiStatus();
  } catch {
    // The result still has to land; the configuration is re-read on the next visit.
  }
  if (state.exports[entryId] !== attempt) {
    return;
  }
  setExport(entryId, {state: next, settings, status});
}

/**
 * The first tap on "Remove from Anki": reads which notes a removal would delete, and holds them for
 * the reader to confirm. A word AnkiDroid no longer has goes straight back to "Add to Anki".
 * Nothing is deleted here.
 */
export async function requestRemoval(entry: ExportEntry, context?: ExportContext): Promise<void> {
  const current = exportStateFor(entry.id);
  if (current.kind !== "done" || state.celebrating === entry.id) {
    return;
  }
  const {outcome} = current;
  const savedSettings = state.exports[entry.id]?.settings ?? state.ankiSettings;
  await runRemoval(entry.id, outcome, async () => {
    const plan = await GatenAnki.removalPlan(buildAnkiCard(entry, context, savedSettings));
    return plan.notes.length === 0 && plan.keptMatches === 0
      ? {kind: "idle"}
      : {kind: "done", outcome, confirm: plan};
  });
}

export async function confirmRemoval(entry: ExportEntry, context?: ExportContext): Promise<void> {
  const current = exportStateFor(entry.id);
  if (current.kind !== "done" || !current.confirm?.notes.length) {
    return;
  }
  const {outcome, confirm} = current;
  const savedSettings = state.exports[entry.id]?.settings ?? state.ankiSettings;
  await runRemoval(entry.id, outcome, async () => {
    const card = buildAnkiCard(entry, context, savedSettings);
    await GatenAnki.removeNotes(
      card,
      confirm.notes.map((note) => note.noteId),
    );
    void GatenHaptics.play("confirm").catch(() => {});
    const stillThere =
      confirm.keptMatches > 0 &&
      (await GatenAnki.isDuplicate(card).catch(() => false));
    return stillThere ? {kind: "done", outcome: "duplicate"} : {kind: "idle"};
  });
}

/** How an Undo of an add ended: [error] says why the note is still in Anki. */
export interface UndoAddResult {
  removed: boolean;
  error?: string;
}

/**
 * Takes back an add the reader just made (Home's "Added … Undo"): deletes the word's notes, but only
 * when every one of them was created at or after [since] — the moment the add began — so a note the
 * reader already had is never touched. Runs under the same guards as a removal, so it waits behind
 * nothing and nothing runs beside it: an entry with a write under way, or that is not done, is left
 * alone.
 */
export async function undoAdd(
  entry: ExportEntry,
  since: number,
  context?: ExportContext,
): Promise<UndoAddResult> {
  const current = rawExportState(entry.id);
  if (isWriting(current)) {
    return {removed: false, error: "Anki is still busy with this word."};
  }
  if (current.kind !== "done" || current.outcome !== "added") {
    return {removed: false};
  }
  let result: UndoAddResult = {removed: false};
  const savedSettings = state.exports[entry.id]?.settings ?? state.ankiSettings;
  await runRemoval(entry.id, "added", async () => {
    const card = buildAnkiCard(entry, context, savedSettings);
    const plan = await GatenAnki.removalPlan(card);
    const noteIds = notesAddedSince(plan.notes, since);
    if (noteIds == null) {
      result = {removed: false, error: "It was already in Anki before this add."};
      return {kind: "done", outcome: "added"};
    }
    if (noteIds.length > 0) {
      await GatenAnki.removeNotes(card, noteIds);
    }
    result = {removed: noteIds.length > 0};
    return {kind: "idle"};
  });
  const after = rawExportState(entry.id);
  if (after.kind === "done" && after.removeError) {
    result = {removed: false, error: after.removeError};
  }
  return result;
}

/** Closes the confirmation; nothing was deleted. */
export function cancelRemoval(entryId: number): void {
  const progress = state.exports[entryId];
  if (progress?.state.kind !== "done" || !progress.state.confirm) {
    return;
  }
  setExport(entryId, {
    ...progress,
    state: {kind: "done", outcome: progress.state.outcome},
  });
}

function celebrate(entryId: number) {
  void GatenHaptics.play("confirm").catch(() => {});
  void GatenHaptics.play("added").catch(() => {});
  set({celebrating: entryId});
  setTimeout(() => {
    if (state.celebrating === entryId) {
      set({celebrating: null});
    }
  }, CELEBRATION_MS);
}

/** Re-reads access and settings after a permission grant; nothing is exported here. */
export async function refreshAnkiStatus(): Promise<void> {
  const {status, settings} = await readConfig();
  set({ankiStatus: status, ankiSettings: settings});
}

/**
 * The export state the word detail reads: the AnkiDroid status and settings, every entry's
 * button state under the current configuration, and the celebration cue.
 */
export function useAnkiExport(): AnkiExport {
  useSyncExternalStore(subscribeAnkiExport, getAnkiExportState);
  return {
    ankiStatus: state.ankiStatus,
    ankiSettings: state.ankiSettings,
    exports: state.exports,
    celebrating: state.celebrating,
    exportFor: exportStateFor,
    prepareExport,
    addToAnki,
    requestRemoval,
    confirmRemoval,
    cancelRemoval,
    undoAdd,
    refreshAnkiStatus,
  };
}
