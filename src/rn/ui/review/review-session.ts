/**
 * Gaten
 * Copyright (C) 2026 Anurag Raut
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

/**
 * The pure rules around a WaniKani review session that are not the prompt order itself: the
 * second-chance nudges, the wrap-up and the session-size choices. They live here, import nothing, and
 * are exercised by `.cjs` tests without a renderer; the store wires them to the session.
 */

// --- Second-chance nudges ---------------------------------------------------------------------
// A nudge is a refusal with a reason: the answer is not counted, the field shakes and buzzes, the
// reader says it again. It exists for answers WaniKani's own review does not mark wrong either — a
// right thing said in the wrong place.

export const NUDGE_THAT_IS_THE_READING = "That's the reading. Type the meaning.";
export const NUDGE_TYPE_KANA = "Type the reading in kana.";
export const NUDGE_THAT_IS_THE_MEANING = "That's the meaning. Type the reading.";
export const NUDGE_DOUBLE_N = "Type “nn” for ん before a vowel or y.";

/** The listed reading a review does not accept, as the bridge carries it. */
export interface ReadingHint {
  reading: string;
  type: string;
}

/** The parts of a review item the nudges read. */
export interface NudgeItem {
  type: string;
  characters: string | null;
  readings: readonly string[];
  readingType?: string | null;
  otherReadings?: readonly ReadingHint[];
}

/** [text] with katakana folded to hiragana, so a katakana answer compares with a reading. */
export function foldToHiragana(text: string): string {
  let folded = "";
  for (const character of text) {
    const code = character.charCodeAt(0);
    // ァ..ヶ fold by 0x60; the prolonged-sound mark and iteration marks stay as they are.
    folded += code >= 0x30a1 && code <= 0x30f6 ? String.fromCharCode(code - 0x60) : character;
  }
  return folded;
}

/**
 * The nudge a *meaning* answer earns when it is a reading of the subject. [kana] is the answer
 * already converted (romaji → hiragana, finished) and is only trusted when it is kana alone; the
 * caller judges the meaning first, so a subject whose meaning happens to spell like its reading is
 * never nudged for the right answer.
 */
export function meaningNudge(kana: string, isKana: boolean, item: NudgeItem): string | null {
  if (!isKana || item.readings.length === 0) return null;
  return item.readings.includes(foldToHiragana(kana)) ? NUDGE_THAT_IS_THE_READING : null;
}

/** "onyomi" → "on'yomi": how a reading type is spoken in a nudge; null for a type with no nudge. */
function readingTypeName(type: string | null | undefined): string | null {
  if (type === "onyomi") return "on'yomi";
  if (type === "kunyomi") return "kun'yomi";
  return null;
}

/**
 * The nudge a *reading* prompt gives before anything is judged: the reader typed the subject itself
 * (the kanji, not its kana). Null when the entry is anything else.
 */
export function readingEntryNudge(typed: string, item: NudgeItem): string | null {
  const characters = item.characters;
  return characters != null && characters !== "" && typed.trim() === characters
    ? NUDGE_TYPE_KANA
    : null;
}

/**
 * The nudge a wrong *reading* earns when it is another reading the kanji has: a kun'yomi where the
 * on'yomi is wanted or the other way round. [judged] is the answer folded to hiragana. Only a kanji
 * is nudged, only when the other reading's type is on'yomi or kun'yomi and differs from the wanted
 * one, and never for an answer the review accepts.
 */
export function readingTypeNudge(judged: string, item: NudgeItem): string | null {
  if (item.type !== "kanji" || item.readings.includes(judged)) return null;
  const wanted = readingTypeName(item.readingType);
  if (wanted == null) return null;
  const match = (item.otherReadings ?? []).find(
    (other) => other.reading === judged && readingTypeName(other.type) != null && other.type !== item.readingType
  );
  return match == null ? null : `We're looking for the ${wanted}`;
}

/** What ん and the kana after it collapse into when the `n` is typed only once. */
const MERGED_N: Record<string, string> = {
  あ: "な", い: "に", う: "ぬ", え: "ね", お: "の", や: "にゃ", ゆ: "にゅ", よ: "にょ",
};

/** Whether [typed] is [reading] with one or more of its ん + vowel/y pairs run together. */
function runsTogether(reading: string, typed: string): boolean {
  if (reading === "") return typed === "";
  const merged = reading[0] === "ん" ? MERGED_N[reading[1]] : undefined;
  if (
    merged != null &&
    typed.startsWith(merged) &&
    runsTogether(reading.slice(2), typed.slice(merged.length))
  ) {
    return true;
  }
  return typed[0] === reading[0] && runsTogether(reading.slice(1), typed.slice(1));
}

/**
 * The nudge a wrong *reading* earns when only the romaji spelling of ん went wrong: `konya` spells
 * こにゃ where こんや is wanted. Never for an answer the review accepts.
 */
export function nConversionNudge(judged: string, readings: readonly string[]): string | null {
  if (readings.includes(judged)) return null;
  return readings.some((reading) => runsTogether(reading, judged)) ? NUDGE_DOUBLE_N : null;
}

// --- Wrap-up ------------------------------------------------------------------------------------

/** How many subjects a wrap-up leaves to finish. */
export const WRAP_UP_SUBJECTS = 10;

/**
 * The prompt order a wrap-up leaves: at most [limit] subjects still owed, a subject being owed while
 * it has a prompt at or after [cursor]. The one on screen and every half-done one (a part answered,
 * another still to come) are always kept, because a review is only sent once the whole subject is
 * answered; the room they leave goes to the subjects next in the queue. When they fill it by
 * themselves, nothing new starts, even if that leaves more than [limit] to finish. Everything behind
 * [cursor] stays and relative order is untouched, so what remains is asked exactly as it was going
 * to be.
 */
export function wrapUpOrder<T extends {index: number}>(
  order: readonly T[],
  cursor: number,
  limit: number = WRAP_UP_SUBJECTS
): T[] {
  const started = new Set(order.slice(0, cursor).map((prompt) => prompt.index));
  const ahead = order.slice(cursor);
  const owed = new Set<number>();
  ahead.forEach((prompt, position) => {
    if (position === 0 || started.has(prompt.index)) owed.add(prompt.index);
  });
  for (const prompt of ahead) {
    if (owed.size >= limit) break;
    owed.add(prompt.index);
  }
  return order.filter((prompt, position) => position < cursor || owed.has(prompt.index));
}

/**
 * The order a toggled-off wrap-up goes back to: the prompts already behind the reader and the one on
 * screen as they stand, then everything the full queue still owes that they do not cover, in the
 * full queue's own order. Nothing is asked twice and nothing the wrap-up dropped is lost.
 */
export function restoreOrder<T extends {index: number; part: string}>(
  full: readonly T[],
  current: readonly T[],
  cursor: number
): T[] {
  const kept = current.slice(0, cursor + 1);
  const key = (prompt: T) => `${prompt.index}:${prompt.part}`;
  const handled = new Set(kept.map(key));
  return kept.concat(full.filter((prompt) => !handled.has(key(prompt))));
}

/**
 * Subject progress through [order] at [cursor], counting subjects rather than prompts so the
 * header reads like WaniKani's own. A subject is done only when the queue asks nothing more of it
 * at or after [cursor] — both its meaning and its reading, including any retries.
 */
export function subjectProgress<T extends {index: number}>(
  order: readonly T[],
  cursor: number
): {done: number; total: number} {
  const subjects = new Set<number>();
  const remaining = new Set<number>();
  const start = Math.max(0, cursor);
  for (let position = 0; position < order.length; position += 1) {
    const subject = order[position].index;
    subjects.add(subject);
    if (position >= start) remaining.add(subject);
  }
  const total = subjects.size;
  return {done: total - remaining.size, total};
}

// --- Session size -------------------------------------------------------------------------------

/** 0 asks for every due subject. */
export const ALL_SESSION_SIZE = 0;

/** The sizes the setting offers, in the order it shows them: 10–100 in tens, then All. */
export const SESSION_SIZES: readonly number[] = [10, 20, 30, 40, 50, 60, 70, 80, 90, 100, ALL_SESSION_SIZE];

/** "All" or the number, as the setting names a size. */
export function sessionSizeLabel(size: number): string {
  return size === ALL_SESSION_SIZE ? "All" : String(size);
}

/** The first [size] subjects of the due queue in its existing order; the whole queue for All. */
export function takeSessionItems<T>(items: readonly T[], size: number): T[] {
  return size > 0 && size < items.length ? items.slice(0, size) : items.slice();
}
