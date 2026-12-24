/**
 * Gaten
 * Copyright (C) 2026 Anurag Raut
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

/**
 * What an answered WaniKani prompt owes the reader: the touch cue its judgement earns — a right
 * answer and a wrong one feel different — and the key that pins the answer field's shake to the wrong
 * one. Both are read from the judgement itself — a review's count of judged answers rising, a lesson's
 * wrong count rising or its queue moving on — so nothing plays again on a re-render, on a keystroke,
 * or on the reader's Continue.
 */
import type {WaniKaniLessonSession, WaniKaniSession} from "./review-store";

/** The two answers, named as the haptics bridge names their patterns. */
export type AnswerTone = "right" | "wrong";

export interface AnswerJudgement {
  tone: AnswerTone;
  /**
   * Identifies this one judgement. Two wrong answers on the same prompt are told apart by a count
   * that every judgement raises (a review's judged answers, a lesson's wrong ones), so a shake fires
   * on each and not on the renders between them.
   */
  key: string;
}

/** The key one judged answer is pinned to: the prompt, its outcome, and the count it raised. */
function judgementKey(
  index: number,
  part: "meaning" | "reading",
  tone: AnswerTone,
  count: number
): string {
  return `${index}:${part}:${tone}:${count}`;
}

/**
 * The judgement a review prompt just reached, or null when this state is not one. Every verdict
 * `wkCheck` lands raises the session's `checks`, so a judgement is that count rising on the same
 * prompt. The phase cannot say it: an edited retry is judged straight from the wrong answer's own
 * stop, and a meaning is judged without awaiting anything, so the screen may see `reviewed` turn into
 * another `reviewed` (or `correct`) and never the `answering` between them. The count is in the key,
 * so each wrong answer shakes once. A screen that mounts straight onto a judged prompt stays silent,
 * because it never saw the count rise; a keystroke, a re-render or Continue leave it as it is.
 */
export function reviewJudgement(
  previous: WaniKaniSession,
  next: WaniKaniSession
): AnswerJudgement | null {
  if (!(next.checks > previous.checks)) return null;
  if (previous.index !== next.index || previous.part !== next.part) return null;
  if (next.phase !== "correct" && next.phase !== "reviewed") return null;
  const tone: AnswerTone = next.phase === "correct" ? "right" : "wrong";
  return {tone, key: judgementKey(next.index, next.part, tone, next.checks)};
}

/**
 * The cue a refused reading earns. Nothing was judged — the entry is not an answer to send, so it is
 * counted against nothing and the prompt stays where it is — but the tap did not go through, so the
 * reader gets the same shake and the same double buzz a wrong answer gets. Read from the refusal
 * arriving, so a keystroke (which clears it) and the renders after it stay silent.
 */
export function reviewRefusal(
  previous: WaniKaniSession,
  next: WaniKaniSession
): AnswerJudgement | null {
  if (previous.phase !== "answering" || next.phase !== "answering") return null;
  if (previous.index !== next.index || previous.part !== next.part) return null;
  if (previous.entryRefused || !next.entryRefused) return null;
  return {tone: "wrong", key: `${next.index}:${next.part}:refused:${next.entry}`};
}

/** What a review prompt owes the reader: its judgement, or the refusal that stood in for one. */
export function reviewCue(previous: WaniKaniSession, next: WaniKaniSession): AnswerJudgement | null {
  return reviewJudgement(previous, next) ?? reviewRefusal(previous, next);
}

/**
 * The judgement a lesson quiz prompt just reached. A wrong one is read from its counter rising. A
 * right one takes two shapes: the queue moving on to its next prompt (WaniKani shows no line for a
 * part that leaves its subject unfinished, so the move itself is the cue), or the finished subject
 * being sent. A retry of that send is not a second judgement: the right answer is already on the
 * line, so its tone does not change again. Continue after a wrong answer moves on too, but from the
 * answer's own stop, so it stays silent.
 */
export function lessonJudgement(
  previous: WaniKaniLessonSession,
  next: WaniKaniLessonSession
): AnswerJudgement | null {
  const wrongs = next.incorrectMeaning + next.incorrectReading;
  if (wrongs > previous.incorrectMeaning + previous.incorrectReading) {
    return {tone: "wrong", key: judgementKey(next.quizIndex, next.part, "wrong", wrongs)};
  }
  if (previous.phase !== "quizzing") return null;
  const sentRight =
    next.phase === "starting" &&
    next.feedback?.tone === "right" &&
    previous.feedback?.tone !== "right";
  const movedOn = next.phase === "quizzing" && next.turn !== previous.turn;
  if (sentRight || movedOn) {
    return {tone: "right", key: judgementKey(next.quizIndex, next.part, "right", wrongs)};
  }
  return null;
}

/** The cue a refused lesson entry earns: the same as a review's, keyed to the card it was typed on. */
export function lessonRefusal(
  previous: WaniKaniLessonSession,
  next: WaniKaniLessonSession
): AnswerJudgement | null {
  if (previous.phase !== "quizzing" || next.phase !== "quizzing") return null;
  if (previous.turn !== next.turn || previous.entryRefused || !next.entryRefused) return null;
  return {tone: "wrong", key: `${next.turn}:refused:${next.entry}`};
}

/** What a lesson prompt owes the reader: its judgement, or the refusal that stood in for one. */
export function lessonCue(
  previous: WaniKaniLessonSession,
  next: WaniKaniLessonSession
): AnswerJudgement | null {
  return lessonJudgement(previous, next) ?? lessonRefusal(previous, next);
}

/**
 * Whether the answer field shakes for [key], the key it last answered being [previous]: yes for a
 * key that has just arrived, and no for the very key it already shook for — which is what keeps the
 * shake to one per wrong answer — nor for the null a right answer clears the key to.
 */
export function answerShake(previous: string | null, key: string | null): boolean {
  return key != null && key !== previous;
}
