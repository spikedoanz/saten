/**
 * Gaten
 * Copyright (C) 2026 Anurag Raut
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

/**
 * The review flow's state, held in a module singleton so it survives leaving the page — the RN port
 * of the shell-owned review view model. A session left open keeps its card, its timer and its open
 * WaniKani details; pushing the page again mid-session lands on the card the reader left.
 *
 * The flow is one pushed page, not a tab: Home's two service cards ask this store for a step and then
 * push the page, which draws whatever step it finds. The steps are the Anki deck list and card
 * session, and the WaniKani connection and review; none of them is a route of its own, because a step
 * is not a page the reader navigates to — Back is the page's own pop.
 *
 * Every provider call goes through a bridge; failures come back as rejections whose `code` is the
 * Kotlin failure's own name (`ANKI_NOT_INSTALLED`, `WK_OFFLINE`, …) with the wrapped detail as the
 * message. AnkiDroid keeps Anki's schedule and WaniKani keeps its own: this file decides what is on
 * screen and when a review is finished, and never what a card or a subject is scheduled for.
 *
 * Nothing here is left in a component, and nothing here hides anything in the shell: a pushed page is
 * full-screen with no bottom bar by the shell's own rule, so the flow does not have to ask for it.
 */
import {isKanaOnly, romajiToHiragana} from "./wanikani-romaji";
import {
  NUDGE_THAT_IS_THE_MEANING,
  meaningNudge,
  nConversionNudge,
  readingEntryNudge,
  readingTypeNudge,
  restoreOrder,
  takeSessionItems,
  wrapUpOrder,
} from "./review-session";
import {meaningMatches} from "./meaning-match";
import {
  hasUnsupportedFieldMarkup,
  isGatenLegacySchema,
  isGatenSixFieldSchema,
  kanjiSourceFor,
  sentenceCardFor,
  type SentenceCard,
} from "./sentence-card";
import {
  lessonQuizQueue,
  lessonStepsOf,
  requeueMissed,
  teachBack,
  teachDone,
  teachForward,
  teachPartsOf,
} from "./wanikani-lesson-steps";
import * as Anki from "../../native/GatenAnki";
import {noteSupportMoment} from "../support/support-moments";
import * as WaniKani from "../../native/GatenWaniKani";
import type {WaniKaniOutboxState} from "../../native/GatenWaniKani";
import {getAnkiDecks, loadAnkiDecks} from "../anki/useAnkiDecks";
import {
  getWaniKaniStats,
  invalidateWaniKaniStats,
  loadWaniKaniStats,
  resetWaniKaniStats,
} from "../analytics/useWaniKaniStats";
import {triggerLookupProgressSync} from "../wanikani/useLookupProgressSync";
import type {
  AnkiCardResult,
  AnkiDeckResult,
  AnkiPreferencesResult,
  AnkiReviewButtons,
} from "../../native/GatenAnki";
import type {
  WaniKaniFailure,
  WaniKaniLessonItem,
  WaniKaniLearningPreferences,
  WaniKaniLessonOverview,
  WaniKaniSavedLesson,
  WaniKaniReviewItem,
  WaniKaniReviewPreferences,
} from "../../native/GatenWaniKani";

/** Why an Anki review cannot go on — the Kotlin AnkiReviewFailure's own names. */
export type ReviewFailure =
  | "NOT_INSTALLED"
  | "PERMISSION"
  | "NOT_SET_UP"
  | "NOT_FOUND"
  | "MALFORMED"
  | "PROVIDER";

/** One card, before (`revealed` false) or after the answer is shown. */
export interface ReviewCard {
  noteId: number;
  modelId: number;
  ord: number;
  deckName: string;
  question: string;
  answer: string;
  css: string;
  fieldNames: string[];
  fields: string[];
  answerFields: {expression: string; reading: string; meaning: string} | null;
  sentenceCard: SentenceCard | null;
  kanjiSource: string;
  /** The sentence the note itself carries, readable offline; null when it has none. */
  exampleSentence: string | null;
  typedAnswer: boolean;
}

/**
 * One subject of a WaniKani review in progress, and how far the reader is through it. The counts are
 * the ones WaniKani's own `POST /reviews` asks for: how many times this subject's meaning and reading
 * were answered wrongly, which is why a wrong attempt is counted where it happened rather than
 * reported at the end.
 */
export interface WaniKaniSession {
  items: WaniKaniReviewItem[];
  /** The prompts the queue asks, in order; `order[cursor]` is the one on screen. */
  order: WaniKaniPrompt[];
  /** How far through `order` the reader is. */
  cursor: number;
  /** The parts the whole queue asks for: a meaning always, and a reading when the subject has one. */
  totalParts: number;
  /** The parts finished before the one on screen, across the whole queue. */
  doneParts: number;
  /** The subject on screen and the part of it being asked — `order[cursor]`, kept for the views. */
  index: number;
  part: "meaning" | "reading";
  /** What is in the field right now. */
  entry: string;
  /**
   * True when the last check refused the entry rather than judging it: a reading that is not kana is
   * not an answer to send, so the prompt says so and stays where it is, counting nothing. Cleared by
   * the next keystroke, so the note goes the moment the reader fixes the answer.
   */
  entryRefused: boolean;
  /**
   * Why the last check refused the entry, when it was a nudge rather than invalid characters: the
   * answer was right in the wrong place ("That's the reading. Type the meaning."). Null means the
   * plain invalid-characters refusal. Cleared with `entryRefused`, by the next keystroke.
   */
  refusalText: string | null;
  /**
   * True once the reader has asked to wrap up: only a few subjects are left to finish
   * (`WRAP_UP_SUBJECTS`), and the session ends with its normal summary.
   */
  wrapUp: boolean;
  /** The queue as it stood before a wrap-up trimmed it, so tapping Wrap up again can restore it. */
  fullOrder: WaniKaniPrompt[] | null;
  /**
   * The wrong answer the reader was stopped on, kept so an edited retry can be told from the
   * unchanged one: the field stays editable at that stop, and Enter judges an entry the reader has
   * changed instead of clearing it. Empty whenever no wrong answer is held.
   */
  reviewedEntry: string;
  /**
   * How many answers this session has judged, right or wrong: raised by every check that lands a
   * verdict, and by nothing else — not a refusal, a nudge, a keystroke or a Continue. The answer cue
   * is read from it rising, because an edited retry is judged straight from the wrong answer's own
   * stop, so the phase alone cannot tell a fresh judgement from the one already on screen.
   */
  checks: number;
  /** The wrong answers recorded for the subject on screen, which is what its review reports. */
  incorrectMeaning: number;
  incorrectReading: number;
  /**
   * The wrong answers recorded for every subject, kept until that subject's review is sent. One
   * subject's meaning and reading are asked apart, so a miss has to outlive leaving its own prompt.
   */
  wrong: {meaning: number; reading: number}[];
  feedback: {tone: "right" | "wrong"; text: string} | null;
  /**
   * True once a part has been answered wrongly and not yet answered correctly: WaniKani asks for the
   * right answer to be typed before the subject moves on, so the next correct check finishes the part
   * the wrong one opened.
   */
  retrying: boolean;
  /**
   * `reviewed` is the wrong answer's own stop and `correct` the right answer's: the result is on
   * screen and the reader continues (the wrong one also types the right answer) before the subject
   * moves on. `submitting` and `submitFailed` are the review being sent, which a correct answer
   * reaches when the reader continues from the subject's last part.
   */
  phase: "answering" | "correct" | "reviewed" | "submitting" | "submitFailed";
  /** Why the last submission failed, or null when it has not failed — or the token was refused. */
  failure: WaniKaniFailure | null;
  /** True when the submission was refused for the token rather than for the network. */
  authRejected: boolean;
}

/**
 * One lesson batch in progress: the subjects being taught and then quizzed, and how far the reader is
 * through them. The quiz is a queue of prompts: a passed one leaves it, a missed one stops on its
 * answer and then moves further back. A lesson is finished with `PUT /assignments/<id>/start`, not
 * with a review, so nothing is sent back until every part of the subject has been passed.
 *
 * Each subject is started the moment its quiz is passed, so leaving mid-batch keeps the ones already
 * finished and returns the rest to the lessons queue.
 */
export interface WaniKaniLessonSession {
  /** The subjects being taught and quizzed in this batch, in WaniKani's lesson order. */
  batch: WaniKaniLessonItem[];
  /** How many lessons are still queued after this batch, for the closing line. */
  remaining: number;
  /**
   * `teaching` one step at a time, then `quizzing` them. `reviewed` is a wrong answer's own stop,
   * and `starting` sends a finished subject.
   */
  phase: "teaching" | "quizzing" | "reviewed" | "starting" | "startFailed";
  /** The subject being taught, and which of its steps is on screen — see `lessonStepsOf`. */
  teachIndex: number;
  teachStep: number;
  /** The quiz prompts still owed; `queue[0]` is the one on screen. */
  queue: WaniKaniPrompt[];
  /** The parts passed so far, one entry per subject of the batch. */
  done: {meaning: boolean; reading: boolean}[];
  /** The subject on screen and the part of it being asked — `queue[0]`, kept for the views. */
  quizIndex: number;
  part: "meaning" | "reading";
  /** Counts the prompts put on screen, so the same prompt asked again starts a fresh card. */
  turn: number;
  entry: string;
  /** As in a review: the last check refused the entry rather than judging it. */
  entryRefused: boolean;
  refusalText: string | null;
  /** Wrong answers across the batch, per part. */
  incorrectMeaning: number;
  incorrectReading: number;
  feedback: {tone: "right" | "wrong"; text: string} | null;
  /** Why the last start failed, or null when it has not failed - or the token was refused. */
  failure: WaniKaniFailure | null;
  /** True when the start was refused for the token rather than for the network. */
  authRejected: boolean;
  /** Parts finished across the whole batch: the teaching steps, then the quiz answers. */
  doneParts: number;
  /** Teaching steps plus quiz parts, the denominator the progress line moves against. */
  totalParts: number;
}

/** How fresh the hub's numbers are, so the page can say what it is showing. */
export type WaniKaniSync = "fresh" | "offline" | "failed";

/** The queues the hub shows, and the reader's level, from one stats snapshot. */
export interface WaniKaniSummary {
  /** The WaniKani level the reader is on. */
  level: number;
  dueNow: number;
  lessonsNow: number;
  /** When the next reviews come up, or null when WaniKani has none scheduled. */
  nextReviewAt: number | null;
  /** Reviews becoming due in the next hour, from the forecast; null when it is not derivable. */
  nextHourCount: number | null;
  /** Epoch milliseconds this snapshot was read, for cache freshness. */
  fetchedAt: number;
  /** Fresh numbers, cached because the device is offline, or a refresh that failed. */
  sync: WaniKaniSync;
  /** Seconds WaniKani asked us to wait, when a rate limit caused the failure. */
  retryAfterSeconds: number | null;
}

export interface WaniKaniHubIssue {
  failure: WaniKaniFailure;
  retryAfterSeconds: number | null;
}

/** Independent queue outcomes keep one failed read from hiding the other study destination. */
export interface WaniKaniHubState {
  kind: "wkHome";
  summary: WaniKaniSummary | null;
  failed: boolean;
  failure: WaniKaniHubIssue | null;
  connection: "connected" | "disconnected" | "expired";
  refreshing: boolean;
  lessonsLocked: boolean;
  pausedLesson: WaniKaniLessonSession | null;
  pausedReview: WaniKaniSession | null;
  reviewFailure: WaniKaniHubIssue | null;
  lessonFailure: WaniKaniHubIssue | null;
  /**
   * What the lessons row knows from the device alone: the Apprentice pause, the account's batch size
   * and the batch left part-way, which survives the app being closed. Null until first read.
   */
  lessonOverview?: WaniKaniLessonOverview | null;
  learningPreferences?: WaniKaniLearningPreferences | null;
  learningPreferencesFailed?: boolean;
  sessionFinished?: boolean;
  /** Finished answers kept on the device and not yet at WaniKani, and any WaniKani refused. */
  outbox?: WaniKaniOutboxState | null;
  /**
   * The one row action the reader is waiting on — the queue or the sync they just tapped — or null
   * when nothing of theirs is in flight. A background refresh leaves it null, so a row the reader
   * did not touch never spins on another read's behalf, and the page can draw the spinner on the
   * row that was tapped rather than over the whole hub.
   */
  pendingAction?: WaniKaniHubPendingAction | null;
}

/** The hub row actions a reader can have in flight, named as the rows are. */
export type WaniKaniHubPendingAction = "reviews" | "lessons" | "sync";

/** What the review screen is doing. */
export type ReviewStep =
  | {
      /**
       * The read that precedes a step: AnkiDroid's status and deck list, or WaniKani's token and
       * queue. The page is pushed before this answers, so it has something honest to draw rather
       * than the step the reader left last time.
       */
      kind: "opening";
      source: "anki" | "waniKani";
    }
  | { kind: "blocked"; failure: ReviewFailure }
  | { kind: "decks"; decks: AnkiDeckResult[]; configuredDeckName: string; filteredEmpty?: boolean }
  | {
      kind: "session";
      card: ReviewCard;
      token: number;
      buttonLabels: string[];
      mediaFiles: string[];
      startedAt: number;
      revealed: boolean;
      remaining: number | null;
      initialTotal: number | null;
      reviewButtons: AnkiReviewButtons;
    }
  | { kind: "done"; deckName: string }
  | {
      kind: "failed";
      failure: ReviewFailure;
      detail?: string;
      /** Ratings still held on the device because they could not be sent. */
      unsent: number;
    }
  | { kind: "wkConnect"; rejected: boolean }
  | WaniKaniHubState
  | { kind: "wkReview"; session: WaniKaniSession }
  | { kind: "wkLesson"; session: WaniKaniLessonSession }
  | {
      kind: "wkFailed";
      failure: WaniKaniFailure;
      retryAfterSeconds: number | null;
      /** Which read to make again when the reader retries. */
      retry: "home" | "reviews" | "lessons";
    };

/** The whole observable state the screen renders from. */
export interface ReviewState {
  step: ReviewStep;
  deck: AnkiDeckResult | null;
  busy: boolean;
  expandedVocabulary: string | null;
  expandedKanji: string | null;
  expandedRadical: number | null;
  /** Whether an Anki rating is still held on the device, and so can be taken back. */
  canUndo: boolean;
  /** An undo is in flight. */
  undoing: boolean;
}

/** What connecting from the connection screen answered, for that screen to say. */
export type WaniKaniConnectOutcome =
  | { status: "connected" }
  | { status: "invalidToken" }
  | { status: "failed"; failure: WaniKaniFailure }
  | { status: "bridge"; message: string };

/**
 * How deep a step sits, so the screen that arrives slides in from the side it was opened from: a move
 * to a deeper step enters forward, a move back enters from the leading edge. The failure-shaped steps
 * stand where the reader met them.
 */
export function stepDepth(step: ReviewStep): number {
  switch (step.kind) {
    case "opening":
    case "blocked":
    case "wkFailed":
      return 0;
    case "decks":
    case "wkConnect":
    case "wkHome":
      return 1;
    case "session":
    case "failed":
    case "wkReview":
    case "wkLesson":
      return 2;
    case "done":
      return 3;
  }
}

/** The steps holding work in progress: the ones backing out of is worth one question first. */
export type ConfirmableStep = Extract<
  ReviewStep,
  { kind: "session" | "wkReview" | "wkLesson" }
>;

/**
 * Whether backing out of [step] is worth one question first. A card on screen, a WaniKani review or a
 * lesson batch is work in progress the reader is in the middle of, so leaving one asks; every other
 * step — a queue that finished, a hub, a failure being read — is free to leave, because there is
 * nothing of the reader's on it to walk away from. The answer narrows the step, so a caller's copy for
 * the question needs a case only for the steps that ask.
 */
export function shouldConfirmLeaving(step: ReviewStep): step is ConfirmableStep {
  switch (step.kind) {
    case "session":
    case "wkReview":
    case "wkLesson":
      return true;
    default:
      return false;
  }
}

/** The failure an Anki bridge rejection carried, without any of the provider's internals. */
function failureOf(error: unknown): { failure: ReviewFailure; detail?: string } {
  if (typeof error !== "object" || error == null) {
    return { failure: "PROVIDER" };
  }
  const code = "code" in error ? error.code : undefined;
  const message = "message" in error ? error.message : undefined;
  const detail = typeof message === "string" && message ? message : undefined;
  const match =
    typeof code === "string" ? /^ANKI_([A-Z_]+)$/.exec(code) : null;
  if (match) {
    const failure = match[1] as ReviewFailure;
    return { failure, detail };
  }
  return { failure: "PROVIDER", detail };
}

/** What a bridge rejection said about the held ratings: how many are unsent, and how far they got. */
function heldInfoOf(error: unknown): { unsent: number; flushedThrough: number } {
  const info =
    typeof error === "object" && error != null && "userInfo" in error
      ? (error.userInfo as { unsent?: number; flushedThrough?: number } | null | undefined)
      : null;
  return { unsent: info?.unsent ?? 0, flushedThrough: info?.flushedThrough ?? 0 };
}

/** The WaniKani failure a bridge rejection carried; a bridge-level error is the network's own. */
function waniKaniFailureOf(error: unknown): WaniKaniFailure {
  if (typeof error === "object" && error != null && "code" in error) {
    const code = error.code;
    const match = typeof code === "string" ? /^WK_([A-Z_]+)$/.exec(code) : null;
    if (match) return match[1] as WaniKaniFailure;
  }
  return "SERVER";
}

/**
 * Whether a shared-stats status is an answer rather than a read still on its way. `idle`,
 * `loading` and `refreshing` are all transient: a caller that has awaited a read and still sees one
 * of them got no answer for its account, so it must read again instead of leaving a skeleton up.
 */
function isTerminalWaniKaniStatus(status: string): boolean {
  return status === "ready" || status === "failed" || status === "needsToken" || status === "authRejected";
}

/** The parts one subject asks for: its meaning, and its reading when WaniKani quizzes one. */
function partsOf(item: Pick<WaniKaniReviewItem, "readings">): number {
  return item.readings.length > 0 ? 2 : 1;
}

/** One prompt of a review session: the subject at `index`, and which part of it is asked. */
export interface WaniKaniPrompt {
  index: number;
  part: "meaning" | "reading";
}

/**
 * How far apart, in prompts, a subject's meaning and reading are asked. WaniKani's own queue asks a
 * subject's two parts one after the other (a gap of one); Gaten spaces them by at least
 * `REVIEW_PROMPT_MIN_GAP` prompts and never more than `REVIEW_PROMPT_MAX_GAP`, so the same subject
 * never asks for both back to back.
 */
export const REVIEW_PROMPT_MIN_GAP = 5;
export const REVIEW_PROMPT_MAX_GAP = 10;

/**
 * The prompts one queue asks with every reading placed exactly [gap] prompts after its meaning.
 * Meanings are asked in subject order; a reading is asked when its own slot comes round, which makes
 * the queue a run of meanings, then a run of their readings, and so on. This is the order the spacing
 * is chosen in; which part of a subject is actually asked first is drawn afterwards, per subject.
 */
function orderWithGap(parts: number[], gap: number): WaniKaniPrompt[] {
  const total = parts.reduce((sum, count) => sum + count, 0);
  const order: WaniKaniPrompt[] = [];
  const meaningAt: number[] = [];
  const asked = new Set<number>();
  let next = 0;
  while (order.length < total) {
    const position = order.length;
    const due = meaningAt.findIndex((at, index) => at + gap === position && !asked.has(index));
    if (due !== -1) {
      order.push({index: due, part: "reading"});
      asked.add(due);
      continue;
    }
    if (next < parts.length) {
      order.push({index: next, part: "meaning"});
      if (parts[next] > 1) meaningAt[next] = position;
      next += 1;
      continue;
    }
    // Short queue: no meaning is left to hold the window open, so the readings still owed are asked
    // at the earliest positions left — the documented fallback.
    const owed = parts.findIndex((count, index) => count > 1 && !asked.has(index));
    order.push({index: owed, part: "reading"});
    asked.add(owed);
  }
  return order;
}

/** How one order rates: fewest adjacent gaps, then fewest short ones, then the tightest shortest gap. */
function rateOrder(order: WaniKaniPrompt[]): number[] {
  const meaningAt = new Map<number, number>();
  let adjacent = 0;
  let short = 0;
  let shortest = Infinity;
  order.forEach((prompt, position) => {
    if (prompt.part === "meaning") {
      meaningAt.set(prompt.index, position);
      return;
    }
    const distance = position - (meaningAt.get(prompt.index) ?? position);
    if (distance < 2) adjacent += 1;
    if (distance < REVIEW_PROMPT_MIN_GAP) short += 1;
    shortest = Math.min(shortest, distance);
  });
  return [adjacent, short, shortest];
}

/** Whether rating [a] beats [b], compared left to right. */
function ratesBetter(a: number[], b: number[]): boolean {
  for (let index = 0; index < a.length; index += 1) {
    if (a[index] !== b[index]) return a[index] < b[index];
  }
  return false;
}

/**
 * The last resort for a reading the queue left no room behind: its meaning is swapped with the
 * meaning of a subject that has no reading, which needs no room of its own, so the reading gains the
 * room without its gap leaving the window. A queue with no such meaning ahead of it has no other
 * order, and the reading follows its meaning directly.
 */
function repairAdjacent(order: WaniKaniPrompt[]): WaniKaniPrompt[] {
  const repaired = order.slice();
  const hasReading = new Set(
    repaired.filter((prompt) => prompt.part === "reading").map((prompt) => prompt.index)
  );
  const meaningAt = new Map<number, number>();
  repaired.forEach((prompt, position) => {
    if (prompt.part === "meaning") meaningAt.set(prompt.index, position);
  });
  repaired.forEach((prompt, position) => {
    if (prompt.part !== "reading") return;
    const meaning = meaningAt.get(prompt.index);
    if (meaning == null || position - meaning >= 2) return;
    let swap = -1;
    let closest = Infinity;
    for (let at = 0; at < meaning; at += 1) {
      const candidate = repaired[at];
      if (candidate.part !== "meaning" || hasReading.has(candidate.index)) continue;
      const distance = position - at;
      if (distance > REVIEW_PROMPT_MAX_GAP || Math.abs(distance - REVIEW_PROMPT_MIN_GAP) >= closest) {
        continue;
      }
      closest = Math.abs(distance - REVIEW_PROMPT_MIN_GAP);
      swap = at;
    }
    if (swap === -1) return;
    const moved = repaired[swap];
    repaired[swap] = repaired[meaning];
    repaired[meaning] = moved;
    meaningAt.set(repaired[swap].index, swap);
    meaningAt.set(repaired[meaning].index, meaning);
  });
  return repaired;
}

/**
 * The order with each two-part subject's pair turned round when the lead drawn for it is its reading.
 * Swapping the two prompts of one subject moves neither of them any closer to the other, so the
 * spacing the order was chosen for — the window, and the never-adjacent rule — survives the draw
 * exactly. One draw per subject that has two parts; `random` is the caller's, so a suite can pin it.
 */
function leadFirst(order: WaniKaniPrompt[], parts: number[], random: () => number): WaniKaniPrompt[] {
  const drawn = order.slice();
  const positions = new Map<number, {meaning: number; reading: number}>();
  drawn.forEach((prompt, position) => {
    const at = positions.get(prompt.index) ?? {meaning: -1, reading: -1};
    at[prompt.part] = position;
    positions.set(prompt.index, at);
  });
  parts.forEach((count, index) => {
    if (count < 2 || random() >= 0.5) return;
    const at = positions.get(index);
    if (at == null || at.meaning < 0 || at.reading < 0) return;
    const held = drawn[at.meaning];
    drawn[at.meaning] = drawn[at.reading];
    drawn[at.reading] = held;
  });
  return drawn;
}

/**
 * The prompts a queue asks, in the order they are asked. A subject's two parts are asked at least
 * `REVIEW_PROMPT_MIN_GAP` and at most `REVIEW_PROMPT_MAX_GAP` prompts apart, so neither is asked next
 * to the other the way WaniKani's own queue asks them. Which of the two is asked first is drawn per
 * subject, so a reading leads as often as a meaning does — neither part is always the first one.
 *
 * The spacing is a run of meanings then a run of their readings, and the run length is taken from the
 * window: the length whose tail is either nothing or a whole run keeps every gap in the window, and
 * the widest shortest gap breaks any remaining tie. A queue too short to hold the window open —
 * nothing left to ask between the last meaning and the readings still owed — degrades to asking those
 * readings at the earliest positions left, still never adjacent when the queue has room for that.
 *
 * `parts` is one entry per subject: 2 when it has a reading to ask, 1 when it does not.
 */
export function buildWaniKaniPromptOrder(
  parts: number[],
  random: () => number = Math.random
): WaniKaniPrompt[] {
  let best = orderWithGap(parts, REVIEW_PROMPT_MIN_GAP);
  let bestRate = rateOrder(best);
  for (let gap = REVIEW_PROMPT_MIN_GAP + 1; gap <= REVIEW_PROMPT_MAX_GAP; gap += 1) {
    const candidate = orderWithGap(parts, gap);
    const rate = rateOrder(candidate);
    if (ratesBetter(rate, bestRate)) {
      best = candidate;
      bestRate = rate;
    }
  }
  return leadFirst(repairAdjacent(best), parts, random);
}

/**
 * WaniKani's own default lesson batch size: what a batch holds until the account's own
 * `lessons_batch_size` (read natively from `GET /user`) says otherwise.
 */
export const LESSON_BATCH_SIZE = 5;

/** A fresh session over [items], at the first prompt of the spaced queue. */
function startWaniKaniSession(items: WaniKaniReviewItem[]): WaniKaniSession {
  const order = buildWaniKaniPromptOrder(items.map(partsOf));
  const first = order[0] ?? {index: 0, part: "meaning" as const};
  return {
    items,
    order,
    cursor: 0,
    totalParts: order.length,
    doneParts: 0,
    index: first.index,
    part: first.part,
    entry: "",
    entryRefused: false,
    refusalText: null,
    wrapUp: false,
    fullOrder: null,
    reviewedEntry: "",
    checks: 0,
    incorrectMeaning: 0,
    incorrectReading: 0,
    wrong: items.map(() => ({meaning: 0, reading: 0})),
    feedback: null,
    retrying: false,
    phase: "answering",
    failure: null,
    authRejected: false,
  };
}

/**
 * Records one wrong answer against the subject on screen, in both the per-subject tally and that
 * subject's own counters. The tally is what survives leaving the prompt, so the subject's review
 * still reports a meaning miss answered several prompts before its reading.
 */
function countWrong(
  session: WaniKaniSession,
  part: "meaning" | "reading"
): Pick<WaniKaniSession, "wrong" | "incorrectMeaning" | "incorrectReading"> {
  const current = session.wrong[session.index] ?? {meaning: 0, reading: 0};
  const next =
    part === "reading"
      ? {meaning: current.meaning, reading: current.reading + 1}
      : {meaning: current.meaning + 1, reading: current.reading};
  return {
    wrong: session.wrong.map((entry, index) => (index === session.index ? next : entry)),
    incorrectMeaning: next.meaning,
    incorrectReading: next.reading,
  };
}

/** The session moved to `order[cursor]`, carrying that subject's own wrong counts and a clear field. */
function atPrompt(session: WaniKaniSession, cursor: number, doneParts: number): WaniKaniSession {
  const prompt = session.order[cursor];
  const wrong = session.wrong[prompt.index] ?? {meaning: 0, reading: 0};
  return {
    ...session,
    cursor,
    index: prompt.index,
    part: prompt.part,
    doneParts,
    entry: "",
    entryRefused: false,
    refusalText: null,
    reviewedEntry: "",
    incorrectMeaning: wrong.meaning,
    incorrectReading: wrong.reading,
    feedback: null,
    retrying: false,
    phase: "answering",
    failure: null,
    authRejected: false,
  };
}

/** The parts a subject is quizzed on. */
function lessonParts(item: WaniKaniLessonItem): ("meaning" | "reading")[] {
  return item.readings.length > 0 ? ["meaning", "reading"] : ["meaning"];
}

function noPartsDone(batch: WaniKaniLessonItem[]): WaniKaniLessonSession["done"] {
  return batch.map(() => ({meaning: false, reading: false}));
}

function withPartDone(
  done: WaniKaniLessonSession["done"],
  prompt: WaniKaniPrompt
): WaniKaniLessonSession["done"] {
  return done.map((entry, index) =>
    index === prompt.index ? {...entry, [prompt.part]: true} : entry
  );
}

/** Whether passing [prompt] passes its subject: every other part of it is already done. */
function finishesSubject(
  batch: WaniKaniLessonItem[],
  done: WaniKaniLessonSession["done"],
  prompt: WaniKaniPrompt
): boolean {
  return lessonParts(batch[prompt.index]).every(
    (part) => part === prompt.part || done[prompt.index][part]
  );
}

/** The lesson moved to the first prompt of [queue], with a clear field. */
function atLessonPrompt(
  session: WaniKaniLessonSession,
  queue: WaniKaniPrompt[],
  doneParts: number
): WaniKaniLessonSession {
  return {
    ...session,
    phase: "quizzing",
    queue,
    quizIndex: queue[0].index,
    part: queue[0].part,
    turn: session.turn + 1,
    entry: "",
    entryRefused: false,
    refusalText: null,
    feedback: null,
    failure: null,
    authRejected: false,
    doneParts,
  };
}

/**
 * The saved place of [session] as the device keeps it: ids, parts and position only. A subject whose
 * quiz passed but whose start is not confirmed (`starting`, `startFailed`) is saved as quizzing with
 * its start pending, so coming back offers to send it again rather than asking the quiz twice. A
 * wrong answer being read is saved with its prompt already moved back, so closing the app does not
 * undo the miss.
 */
export function savedLessonOf(session: WaniKaniLessonSession): WaniKaniSavedLesson {
  const queue = session.phase === "reviewed" ? requeueMissed(session.queue) : session.queue;
  const head = queue[0] ?? {index: session.quizIndex, part: session.part};
  return {
    subjectIds: session.batch.map((item) => item.subjectId),
    phase: session.phase === "teaching" ? "teaching" : "quizzing",
    teachIndex: session.teachIndex,
    teachStep: session.teachStep,
    quizIndex: head.index,
    part: head.part,
    incorrectMeaning: session.incorrectMeaning,
    incorrectReading: session.incorrectReading,
    startPending: session.phase === "starting" || session.phase === "startFailed",
    queue: queue.map((prompt) => ({
      subjectId: session.batch[prompt.index].subjectId,
      part: prompt.part,
    })),
    done: session.batch.flatMap((item, index) =>
      lessonParts(item)
        .filter((part) => session.done[index][part])
        .map((part) => ({subjectId: item.subjectId, part}))
    ),
  };
}

/**
 * The quiz [progress] describes over [batch]. A record with no queue is one written before the quiz
 * had one: it was asked in order, so everything ahead of its position is passed. Any part that is
 * neither passed nor queued is asked at the end, so a damaged record can never skip a question.
 */
function restoreQuiz(
  batch: WaniKaniLessonItem[],
  progress: WaniKaniSavedLesson
): Pick<WaniKaniLessonSession, "queue" | "done"> {
  const full: WaniKaniPrompt[] = lessonQuizQueue(batch);
  let done = noPartsDone(batch);
  const queue: WaniKaniPrompt[] = [];
  const key = (prompt: WaniKaniPrompt) => `${prompt.index}:${prompt.part}`;
  const asked = new Set(full.map(key));
  if (progress.queue != null && progress.queue.length > 0) {
    const toPrompt = (saved: {subjectId: number; part: "meaning" | "reading"}) => {
      const index = batch.findIndex((item) => item.subjectId === saved.subjectId);
      const prompt = {index, part: saved.part};
      return asked.has(key(prompt)) ? prompt : null;
    };
    for (const saved of progress.done ?? []) {
      const prompt = toPrompt(saved);
      if (prompt != null) done = withPartDone(done, prompt);
    }
    const queued = new Set<string>();
    for (const saved of progress.queue) {
      const prompt = toPrompt(saved);
      if (prompt == null || done[prompt.index][prompt.part] || queued.has(key(prompt))) continue;
      queued.add(key(prompt));
      queue.push(prompt);
    }
    queue.push(
      ...full.filter((prompt) => !done[prompt.index][prompt.part] && !queued.has(key(prompt)))
    );
  } else {
    const quizIndex = Math.min(Math.max(0, progress.quizIndex), Math.max(0, batch.length - 1));
    const part =
      progress.part === "reading" && batch[quizIndex].readings.length > 0 ? "reading" : "meaning";
    const position = full.findIndex((prompt) => prompt.index === quizIndex && prompt.part === part);
    for (const prompt of full.slice(0, position)) done = withPartDone(done, prompt);
    queue.push(...full.slice(position));
  }
  // Subjects still waiting with nothing left to ask: ask them again rather than strand them.
  return queue.length > 0 ? {queue, done} : {queue: full, done: noPartsDone(batch)};
}

/**
 * A lesson session continued from [progress] over [batch], the subjects still waiting in the order
 * they were saved. Every position is clamped to what the batch really holds, so a stale record can
 * never point past it. A subject whose start was pending comes back as `startFailed`, which is the
 * state that offers to send it again.
 */
export function restoreLessonSession(
  batch: WaniKaniLessonItem[],
  progress: WaniKaniSavedLesson,
  remaining: number
): WaniKaniLessonSession {
  const base = startWaniKaniLessonSession(batch, remaining);
  const last = Math.max(0, batch.length - 1);
  if (progress.phase === "teaching") {
    const teachIndex = Math.min(Math.max(0, progress.teachIndex), last);
    const teachStep = Math.min(
      Math.max(0, progress.teachStep),
      lessonStepsOf(batch[teachIndex]).length - 1
    );
    return {...base, teachIndex, teachStep, doneParts: teachDone(batch, teachIndex, teachStep)};
  }
  const {queue, done} = restoreQuiz(batch, progress);
  const passed = done.reduce(
    (total, entry) => total + Number(entry.meaning) + Number(entry.reading),
    0
  );
  return {
    ...base,
    phase: progress.startPending && finishesSubject(batch, done, queue[0]) ? "startFailed" : "quizzing",
    teachIndex: last,
    teachStep: 0,
    queue,
    done,
    quizIndex: queue[0].index,
    part: queue[0].part,
    incorrectMeaning: Math.max(0, progress.incorrectMeaning),
    incorrectReading: Math.max(0, progress.incorrectReading),
    doneParts: teachPartsOf(batch) + passed,
  };
}

// --- Answer checks shared by reviews and lessons --------------------------------------------------

/** What the checks read from the subject being asked, which a review item and a lesson item carry. */
type AnswerItem = Pick<
  WaniKaniReviewItem,
  "type" | "characters" | "meanings" | "readings" | "readingType" | "otherReadings"
>;

/** [text] as the answer field would hold it, converted keystroke by keystroke. */
function asTypedInField(text: string): string {
  let value = "";
  for (const character of text) value = romajiToHiragana(value + character);
  return romajiToHiragana(value, true).toLowerCase();
}

/**
 * Whether a non-kana entry on a reading prompt is English: one of the meanings, as typed or as the
 * field's live conversion leaves it (`eat` reads `えあt`), or words the conversion could not touch.
 */
function isEnglishAnswer(typed: string, meanings: readonly string[]): boolean {
  // A verb's meaning is as often typed without its "to".
  const accepted = [...meanings, ...meanings.map((meaning) => meaning.replace(/^to /i, ""))];
  if (meaningMatches(typed, accepted)) return true;
  const converted = romajiToHiragana(typed, true).toLowerCase();
  if (accepted.some((meaning) => asTypedInField(meaning.toLowerCase()) === converted)) return true;
  if (/\s/.test(converted) && /[a-z]/.test(converted)) return true;
  return /^[a-z]{3,}$/i.test(typed) && converted === typed.toLowerCase();
}

/**
 * What a typed answer earns before it is judged: a refusal, which counts nothing and judges nothing
 * ([text] says why when it is more than "not kana"), or the kana to judge — null for a meaning.
 */
function precheckAnswer(
  typed: string,
  part: "meaning" | "reading",
  item: AnswerItem
): {refused: true; text: string | null} | {refused: false; kana: string | null} {
  // A reading is judged in kana, so the field's text is finished the way the judgement finishes it
  // before anything is asked of it. The field converts as the reader types, which leaves a trailing
  // `n` unresolved — `hon` reads `ほn` on screen — and refusing that would refuse the reading it
  // spells. The finished kana is what the guard checks and what the judgement compares.
  if (part === "reading") {
    // The subject itself typed back at it — the kanji, not its kana.
    const nudge = readingEntryNudge(typed, item);
    if (nudge != null) return {refused: true, text: nudge};
    const kana = romajiToHiragana(typed, true);
    if (!isKanaOnly(kana)) {
      return {
        refused: true,
        text: isEnglishAnswer(typed, item.meanings) ? NUDGE_THAT_IS_THE_MEANING : null,
      };
    }
    return {refused: false, kana};
  }
  if (!meaningMatches(typed, item.meanings)) {
    // A reading given where the meaning was asked for: right thing, wrong prompt.
    const converted = romajiToHiragana(typed, true);
    const nudge = meaningNudge(converted, isKanaOnly(converted), item);
    if (nudge != null) return {refused: true, text: nudge};
  }
  return {refused: false, kana: null};
}

/** Judges a reading: whether it is accepted, what was heard, and the nudge a near miss earns. */
async function judgeReading(
  kana: string,
  item: AnswerItem
): Promise<{correct: boolean; heard: string | null; nudge: string | null}> {
  const judged = await WaniKani.readingAnswer(kana);
  const correct = item.readings.includes(judged);
  // The kun'yomi where the on'yomi is wanted (or the reverse) is another reading of the same kanji,
  // and a lone `n` for ん is a spelling slip: said again, not counted against the reader.
  const nudge = correct
    ? null
    : readingTypeNudge(judged, item) ?? nConversionNudge(judged, item.readings);
  return {correct, heard: judged, nudge};
}

/** How long without a rating before the held ones are sent. */
const HELD_IDLE_FLUSH_MS = 60_000;

/** Count the current card as remaining. An unknown queue has no meaningful progress fraction. */
export function ankiSessionProgress(
  remaining: number | null,
  initialTotal: number | null
): { label: string; value: number | null } {
  if (remaining == null || remaining < 1) {
    return { label: "—", value: null };
  }
  const value =
    initialTotal != null && initialTotal > 0
      ? Math.max(0, Math.min(1, (initialTotal - remaining) / initialTotal))
      : null;
  return { label: `${remaining} remaining`, value };
}

interface HeldSnapshot {
  seq: number;
  card: ReviewCard;
}

/** A fresh lesson batch over [batch], at the first teaching card. */
function startWaniKaniLessonSession(
  batch: WaniKaniLessonItem[],
  remaining: number
): WaniKaniLessonSession {
  return {
    batch,
    remaining,
    phase: "teaching",
    teachIndex: 0,
    teachStep: 0,
    queue: lessonQuizQueue(batch),
    done: noPartsDone(batch),
    quizIndex: 0,
    part: "meaning",
    turn: 0,
    entry: "",
    entryRefused: false,
    refusalText: null,
    incorrectMeaning: 0,
    incorrectReading: 0,
    feedback: null,
    failure: null,
    authRejected: false,
    doneParts: 0,
    totalParts: teachPartsOf(batch) + batch.reduce((total, item) => total + partsOf(item), 0),
  };
}

type StepListener = (state: ReviewState) => void;

class ReviewStore {
  private state: ReviewState = {
    step: { kind: "opening", source: "anki" },
    deck: null,
    busy: false,
    expandedVocabulary: null,
    expandedKanji: null,
    expandedRadical: null,
    canUndo: false,
    undoing: false,
  };

  private stepListeners = new Set<StepListener>();

  /**
   * A lesson batch left part-way. Held here rather than in the step so the hub can offer to resume it
   * after the reader has looked at reviews in between; cleared when the batch is finished.
   */
  private pausedLesson: WaniKaniLessonSession | null = null;
  private pausedReview: WaniKaniSession | null = null;
  /** The last on-device read of the lessons row's state: Apprentice pause, batch size, saved batch. */
  private lessonOverview: WaniKaniLessonOverview | null = null;
  /** What was last written to the device for the batch in progress, so an unchanged place is not rewritten. */
  private savedLessonKey: string | null = null;
  /** The reader's autoplay setting, read when a review begins. */
  private autoplayAudio = false;
  /** The last read of the on-device outbox; null until one has been made. */
  private outbox: WaniKaniOutboxState | null = null;
  private hubRequest = 0;
  private lastHub: WaniKaniHubState | null = null;
  /**
   * The hub row action in flight, and the token that owns it. The token is what keeps a superseded
   * action's completion from clearing a newer action's spinner or a reset hub's clean state.
   */
  private pendingAction: WaniKaniHubPendingAction | null = null;
  private pendingToken = 0;
  /** Absolute queue-only rate limit; the shared stats store only knows waits from summary reads. */
  private queueRetryAt: number | null = null;
  /** When the app went to the background with a card on screen, so the time spent away can be
   *  taken back out of AnkiDroid's answer time. */
  private pausedAt: number | null = null;
  /**
   * The ratings of this session still held on the device, oldest first. The bridge keeps the ratings
   * themselves; this mirrors which are left, with what it takes to draw their cards again.
   */
  private held: HeldSnapshot[] = [];
  private idleFlush: ReturnType<typeof setTimeout> | null = null;
  private initialTotal: number | null = null;
  private reviewButtons: AnkiReviewButtons = "FOUR_BUTTONS";

  getState(): ReviewState {
    return this.state;
  }

  subscribe(listener: StepListener): { remove: () => void } {
    this.stepListeners.add(listener);
    return { remove: () => this.stepListeners.delete(listener) };
  }

  private set(patch: Partial<ReviewState>) {
    this.state = { ...this.state, ...patch };
    if (patch.step?.kind === "wkHome") this.lastHub = patch.step;
    if (patch.step?.kind === "wkReview") this.pausedReview = patch.step.session;
    if (patch.step?.kind === "wkLesson") {
      this.pausedLesson = patch.step.session;
      this.persistLesson(patch.step.session);
    }
    for (const listener of this.stepListeners) listener(this.state);
  }

  private setBusy(busy: boolean) {
    this.set({ busy });
  }

  /** Runs `action` only when no provider call is in flight. */
  private ifIdle(action: () => void) {
    if (this.state.busy) return;
    action();
  }

  /**
   * Marks `action` as the row the reader is waiting on and hands back the token that ends it. The
   * token is bumped by a reset or a newer action, so a late completion can only ever clear the
   * spinner it started.
   */
  private beginPending(action: WaniKaniHubPendingAction): number {
    this.pendingAction = action;
    const token = ++this.pendingToken;
    if (this.state.step.kind === "wkHome") this.set({step: this.hubStep()});
    return token;
  }

  /** Clears the pending row, unless a reset or a newer action has taken its place. */
  private endPending(token: number): void {
    if (token !== this.pendingToken) return;
    this.pendingAction = null;
    if (this.state.step.kind === "wkHome") this.set({step: this.hubStep()});
  }

  /** Forgets the pending row outright: an account change, or a fresh entry that supersedes it. */
  private clearPending(): void {
    this.pendingToken += 1;
    this.pendingAction = null;
  }

  /**
   * Seconds a rate limit still asks the reader to wait, or null when no wait is in force. Queue
   * reads can be rate-limited independently of the shared summary, so the later deadline wins.
   */
  private rateLimitWaitSeconds(): number | null {
    const now = Date.now();
    if (this.queueRetryAt != null && this.queueRetryAt <= now) this.queueRetryAt = null;
    const retryAt = Math.max(getWaniKaniStats().retryAt ?? 0, this.queueRetryAt ?? 0);
    const seconds = Math.ceil((retryAt - now) / 1000);
    return seconds > 0 ? seconds : null;
  }

  /** Retains a queue's explicit wait without shortening an overlapping shared-summary wait. */
  private rememberQueueRateLimit(retryAfterSeconds: number | null | undefined): void {
    if (retryAfterSeconds == null) return;
    this.queueRetryAt = Math.max(this.queueRetryAt ?? 0, Date.now() + retryAfterSeconds * 1000);
  }

  /** States a blocked explicit sync without spending a summary request during the queue's wait. */
  private showRateLimitWait(wait: number): void {
    const summary = this.state.step.kind === "wkHome" ? this.state.step.summary : this.lastHub?.summary;
    this.set({step: this.hubStep({
      refreshing: false,
      failed: summary == null,
      summary: summary == null ? null : {...summary, sync: "failed", retryAfterSeconds: wait},
      failure: {failure: "RATE_LIMITED", retryAfterSeconds: wait},
    })});
  }

  private collapseDetails() {
    this.set({ expandedVocabulary: null, expandedKanji: null, expandedRadical: null });
  }

  /**
   * What entering the flow from Home's Anki card asks for: AnkiDroid's own status and its deck list,
   * read through the store Home's card draws from, so the two can never show different decks or
   * different counts. A service that cannot be used at all — not installed, no permission, no
   * collection — is stated where the reader tapped, rather than as an empty deck list.
   */
  openAnki() {
    this.ifIdle(() => {
      // Queue reads no longer hold global busy. Retire their ownership before the Anki picker becomes
      // visible so a late WaniKani answer cannot replace it.
      this.hubRequest += 1;
      this.clearPending();
      // Back to the picker, whatever step was left behind: the deck that was being studied is not
      // the one this entry chose.
      this.set({ deck: null, step: { kind: "opening", source: "anki" } });
      void this.readDecks();
    });
  }

  /** Reads the deck list, fresh, and lands on it. */
  openDecks() {
    if (this.state.busy) return;
    void this.readDecks();
  }

  /**
   * One read of the shared deck list, then the picker it feeds — or the state that stops it. Busy is
   * held across the whole read, so two taps in one frame cannot start two.
   */
  private async readDecks(): Promise<void> {
    this.setBusy(true);
    this.collapseDetails();
    try {
      let unsent: unknown = null;
      try {
        await this.sendHeld(false);
      } catch (error) {
        unsent = error;
      }
      this.forgetUndo();
      await loadAnkiDecks(true);
      const {failure, decks, studyDecks, configuredDeckName} = getAnkiDecks();
      if (failure === "NOT_INSTALLED" || failure === "PERMISSION" || failure === "NOT_SET_UP") {
        // Stated where the reader tapped: an empty deck list would read as "nothing to study", and
        // none of these is retried away by asking again.
        this.set({step: {kind: "blocked", failure}});
        return;
      }
      if (failure != null || decks == null || studyDecks == null) {
        this.set({step: {kind: "failed", failure: failure ?? "PROVIDER",
          unsent: heldInfoOf(unsent).unsent}});
        return;
      }
      if (unsent != null) {
        this.set({step: {kind: "failed", ...failureOf(unsent), unsent: heldInfoOf(unsent).unsent}});
        return;
      }
      this.set({step: {kind: "decks", decks: studyDecks, configuredDeckName,
        filteredEmpty: studyDecks.length === 0 && decks.length > 0}});
    } finally {
      this.setBusy(false);
    }
  }

  /** The permission dialog came back refused, so review cannot run yet. */
  permissionDenied() {
    this.set({ step: { kind: "blocked", failure: "PERMISSION" } });
  }

  /**
   * Keeps the batch's place on the device whenever it moves - not on a keystroke - so the batch
   * survives the process being killed. Best-effort: a place that could not be kept costs only the
   * resume offer, never the lesson in front of the reader.
   */
  private persistLesson(session: WaniKaniLessonSession) {
    const saved = savedLessonOf(session);
    const key = JSON.stringify(saved);
    if (key === this.savedLessonKey) return;
    this.savedLessonKey = key;
    try {
      void WaniKani.saveLessonProgress(saved).catch(() => {
        this.savedLessonKey = null;
      });
    } catch {
      this.savedLessonKey = null;
    }
  }

  /** The batch is finished or gone: forget it here and on the device. */
  private clearPausedLesson() {
    this.pausedLesson = null;
    this.savedLessonKey = null;
    if (this.lessonOverview != null) this.lessonOverview = {...this.lessonOverview, saved: null};
    try {
      void WaniKani.clearLessonProgress().catch(() => {});
    } catch {
      // Nothing more to do: the next resume revalidates against the live queue anyway.
    }
  }

  /** A lesson setting changed in Settings: the hub re-reads the lessons row's state the next time it is read. */
  lessonSettingsChanged() {
    void this.readLessonOverview(this.hubRequest);
  }

  /** Reads the lessons row's on-device state and shows it on the hub when it is still the hub. */
  private async readLessonOverview(request: number): Promise<void> {
    let overview: WaniKaniLessonOverview | null = null;
    try {
      overview = await WaniKani.lessonOverview();
    } catch {
      overview = null;
    }
    if (request !== this.hubRequest) return;
    this.lessonOverview = overview;
    if (this.state.step.kind === "wkHome") this.set({step: this.hubStep()});
  }

  /** A deck removed in Settings must not resume through an old session retained by the store. */
  studyDeckSelectionChanged(ids: number[] | null) {
    if (ids != null && this.state.deck != null && !ids.includes(this.state.deck.id)) {
      // A failure here keeps the ratings held; opening the deck list tries them again.
      void this.sendHeld().catch(() => {});
      this.forgetUndo();
      this.set({deck: null, step: {kind: "opening", source: "anki"}});
    }
  }

  setReviewButtons(mode: AnkiReviewButtons) {
    this.reviewButtons = mode;
    if (this.state.step.kind === "session" && this.state.step.reviewButtons !== mode) {
      this.set({step: {...this.state.step, reviewButtons: mode}});
    }
  }

  /**
   * Opens WaniKani, preserving an unfinished session until the reader chooses to resume it. The read
   * decides where to land, so nothing is drawn until it answers: a token that is missing, or one
   * WaniKani refuses, opens the connection page, which is the only screen that can fix it.
   */
  openWaniKani() {
    this.ifIdle(() => {
      if (this.state.step.kind === "wkLesson") this.pausedLesson = this.state.step.session;
      if (this.state.step.kind === "wkReview") this.pausedReview = this.state.step.session;
      // The configuration read is part of this visit too. Bump first, before it awaits, so an
      // earlier entry cannot reopen WaniKani after a provider switch or account reset.
      this.clearPending();
      const request = ++this.hubRequest;
      this.set({ deck: null, step: { kind: "opening", source: "waniKani" } });
      this.setBusy(true);
      void (async () => {
        try {
          const configured = await WaniKani.isConfigured();
          if (request !== this.hubRequest) return;
          // Only the configuration gate is globally busy. The hub's refresh shows its own loading
          // state so cached rows remain available while the summary is read.
          this.setBusy(false);
          if (!configured) {
            this.accountUnavailable("disconnected");
            return;
          }
          void this.enterWaniKaniHome();
        } catch (error) {
          if (request !== this.hubRequest) return;
          this.set({step: this.hubStep({failed: true, refreshing: false,
            failure: {failure: waniKaniFailureOf(error), retryAfterSeconds: null}})});
        } finally {
          if (request === this.hubRequest) this.setBusy(false);
        }
      })();
    });
  }

  /** Forget account-specific queues and sessions whenever credentials change. */
  resetWaniKaniAccount() {
    this.hubRequest += 1;
    this.clearPending();
    this.queueRetryAt = null;
    this.lastHub = null;
    this.pausedLesson = null;
    this.savedLessonKey = null;
    this.lessonOverview = null;
    this.pausedReview = null;
    // Reset deliberately retires the configuration gate too; its stale finally is still forbidden
    // from clearing any later action.
    this.setBusy(false);
    if (this.state.step.kind.startsWith("wk")) {
      this.set({step: {kind: "opening", source: "waniKani"}});
    }
  }

  /**
   * The token is gone, or WaniKani refuses it. Both open the connection page: the hub can only say
   * the queues are unreachable, and this is the one screen where the reader can do something about
   * it. A refused token is carried over so the page explains why it is being asked for again.
   */
  private accountUnavailable(connection: "disconnected" | "expired") {
    this.resetWaniKaniAccount();
    this.set({step: {kind: "wkConnect", rejected: connection === "expired"}});
  }

  /**
   * The same loss, met from a queue the reader asked for inside the hub: the failure belongs to that
   * queue, so the hub stays up and its own row explains it rather than dropping the reader out.
   */
  private accountUnavailableInSession(connection: "disconnected" | "expired") {
    this.resetWaniKaniAccount();
    this.set({step: this.hubStep({connection})});
  }

  showWaniKaniConnect() {
    this.ifIdle(() => {
      const rejected = this.state.step.kind === "wkHome" && this.state.step.connection === "expired";
      this.set({step: {kind: "wkConnect", rejected}});
    });
  }

  /** Retain confirmed data and independent queue failures when one section changes. */
  private hubStep(patch: Partial<WaniKaniHubState> = {}): WaniKaniHubState {
    const step = this.state.step.kind === "wkHome" ? this.state.step : this.lastHub;
    return {
      kind: "wkHome",
      summary: step?.summary ?? null,
      failed: step?.failed ?? false,
      failure: step?.failure ?? null,
      connection: step?.connection ?? "connected",
      refreshing: step?.refreshing ?? false,
      lessonsLocked: step?.lessonsLocked ?? false,
      pausedLesson: this.pausedLesson,
      pausedReview: this.pausedReview,
      reviewFailure: step?.reviewFailure ?? null,
      lessonFailure: step?.lessonFailure ?? null,
      lessonOverview: this.lessonOverview,
      learningPreferences: step?.learningPreferences ?? null,
      learningPreferencesFailed: step?.learningPreferencesFailed ?? false,
      sessionFinished: step?.sessionFinished ?? false,
      outbox: this.outbox,
      pendingAction: this.pendingAction,
      ...patch,
    };
  }

  /**
   * Refresh both summary counts without blanking confirmed values; ignore superseded reads. The
   * counts themselves are read through the store Home's card and the dashboard draw from, so one
   * read serves all three surfaces and they cannot disagree about what is due. The lesson budget
   * stays this page's own read: nothing else in the app has a use for it.
   *
   * `force` is the reader's own sync, or the re-read a finished session or a fresh connection asks
   * for. A plain hub entry leaves it off, and the shared store then answers from its own cache when
   * the numbers are young instead of spending a run of requests to learn what it already knows.
   * `sessionFinished` marks the re-read a finished session asks for, so the rows say they are
   * updating rather than celebrating a completion they have not confirmed.
   */
  private async enterWaniKaniHome(
    options: {force?: boolean; sessionFinished?: boolean} = {},
  ): Promise<void> {
    if (options.sessionFinished) {
      noteSupportMoment();
    }
    const request = ++this.hubRequest;
    void this.syncOutbox(false);
    void this.readLessonOverview(request);
    this.set({step: this.hubStep({refreshing: true, failed: false, failure: null,
      ...(options.sessionFinished ? {sessionFinished: true} : {})})});
    const learning = WaniKani.getLearningPreferences().then(
      (preferences) => ({preferences, failed: false}),
      () => ({preferences: null, failed: true}),
    );
    // A read a reset superseded answers nothing at all: the store it wrote to no longer exists, so
    // the hub would sit on its skeletons forever. Read again rather than take that for an answer.
    // The retry is bounded, so a store that is forgotten in a loop cannot keep this page spinning,
    // and it joins any read already in flight instead of starting a second run of requests.
    let stats = getWaniKaniStats();
    for (let attempt = 0; attempt < 2; attempt += 1) {
      await loadWaniKaniStats(options.force === true);
      if (request !== this.hubRequest || this.state.step.kind !== "wkHome") return;
      // The snapshot is read back from the store, never taken from the promise's own answer: a read
      // this call joined — Home's card's, or another surface's — writes that same singleton, and
      // reading it here is what keeps a coalesced or racing read from losing its snapshot.
      stats = getWaniKaniStats();
      if (isTerminalWaniKaniStatus(stats.status)) break;
    }
    this.settleWaniKaniHub(request, await learning);
  }

  /**
   * The app came back to an open hub: the queues may have moved on while it was away, so the counts
   * and the local daily budget are both read again — the same pair the hub opens with. Nothing is
   * bumped here: a background read must not supersede a queue the reader is already starting, and
   * its answer is dropped the moment an account reset or a newer hub entry takes over.
   */
  private async refreshWaniKaniHub(): Promise<void> {
    const request = this.hubRequest;
    void this.syncOutbox(false);
    void this.readLessonOverview(request);
    this.set({step: this.hubStep({refreshing: true})});
    const learning = WaniKani.getLearningPreferences().then(
      (preferences) => ({preferences, failed: false}),
      () => ({preferences: null, failed: true}),
    );
    await loadWaniKaniStats(false);
    this.settleWaniKaniHub(request, await learning);
  }

  /**
   * Applies one read of the shared store, and the local daily budget beside it, to the hub. A read
   * whose request token has been superseded answers nothing at all, so an old answer can never
   * overwrite an account that has since been replaced, or a row the reader has since started.
   */
  private settleWaniKaniHub(
    request: number,
    learning: {preferences: WaniKaniLearningPreferences | null; failed: boolean},
  ): void {
    if (request !== this.hubRequest || this.state.step.kind !== "wkHome") return;
    this.set({step: this.hubStep({
      learningPreferences: learning.preferences,
      learningPreferencesFailed: learning.failed,
    })});
    // The budget read above gave a reset another window: take the store as it stands now, not as it
    // stood when the read finished, so an account forgotten mid-flight is not shown as current.
    const stats = getWaniKaniStats();
    // A store with no answer at all (a reset landed between the reads, or one is still on its way)
    // would leave the hub on its skeletons with no way out: state the sync failed so it offers a retry.
    if (stats.status === "idle" || stats.status === "loading") {
      this.set({step: this.hubStep({
        failed: true, refreshing: false, failure: {failure: "SERVER", retryAfterSeconds: null},
      })});
      return;
    }
    switch (stats.status) {
      case "ready": {
        const snapshot = stats.snapshot;
        if (snapshot == null) return;
        const failure = stats.failure;
        // A message and no named failure means the bridge itself rejected the call rather than
        // WaniKani answering: that is the sync the hub offers a retry for.
        const rejected = stats.message != null;
        const forecast = snapshot.forecast;
        this.set({step: this.hubStep({
          summary: {
            level: snapshot.level,
            dueNow: snapshot.dueNow,
            lessonsNow: snapshot.lessonsNow,
            nextReviewAt: snapshot.nextReviewAt,
            nextHourCount: forecast.length > 1 ? forecast[1].count : null,
            fetchedAt: snapshot.fetchedAt,
            sync: !stats.stale && failure == null ? "fresh" : failure === "OFFLINE" ? "offline" : "failed",
            retryAfterSeconds: stats.retryAfterSeconds,
          },
          connection: "connected", refreshing: false, failed: rejected,
          ...(!stats.stale && failure == null ? {sessionFinished: false} : {}),
          failure: rejected
            ? {failure: "SERVER", retryAfterSeconds: null}
            : failure == null ? null : {failure, retryAfterSeconds: stats.retryAfterSeconds},
        })});
        return;
      }
      case "refreshing":
        // A read another surface started is still on its way: what is confirmed stays up. With
        // nothing confirmed — a first connect whose read was superseded — say the sync failed
        // rather than leave the skeleton with no way out.
        if (this.lastHub?.summary == null) {
          this.set({step: this.hubStep({
            failed: true, refreshing: false, failure: {failure: "SERVER", retryAfterSeconds: null},
          })});
          return;
        }
        this.set({step: this.hubStep({refreshing: true})});
        return;
      case "needsToken":
        this.accountUnavailable("disconnected");
        return;
      case "authRejected":
        this.accountUnavailable("expired");
        return;
      case "failed":
        this.set({step: this.hubStep({
          failed: true, refreshing: false,
          summary: this.lastHub?.summary == null ? null : {...this.lastHub.summary,
            sync: stats.failure === "OFFLINE" ? "offline" : "failed"},
          failure: {failure: stats.failure ?? "SERVER", retryAfterSeconds: stats.retryAfterSeconds},
        })});
        return;
    }
  }

  /**
   * Retry a summary read; queue-specific failures remain until that queue is read successfully. The
   * reader's own tap is what this is, so it forces the read past the cache and shows as the sync
   * row's own pending action — never as the whole hub's busy state, which would lock the other row.
   */
  retryWaniKaniSync() {
    if (this.state.busy || this.pendingAction != null) return;
    const wait = this.rateLimitWaitSeconds();
    if (wait != null) {
      this.showRateLimitWait(wait);
      return;
    }
    const token = this.beginPending("sync");
    void (async () => {
      try {
        await this.enterWaniKaniHome({force: true});
      } catch (error) {
        // `enterWaniKaniHome` advances the hub generation itself. The pending token, rather than
        // that generation, owns this explicit retry and prevents a retired retry from repainting.
        if (token !== this.pendingToken || this.state.step.kind !== "wkHome") return;
        const summary = this.state.step.summary;
        this.set({step: this.hubStep({failed: true, refreshing: false,
          summary: summary == null ? null : {...summary, sync: "failed"},
          failure: {failure: waniKaniFailureOf(error), retryAfterSeconds: null}})});
      } finally {
        this.endPending(token);
      }
    })();
  }

  /** Start a fresh queue, or resume the exact saved answer and submission state. */
  startReviews() {
    if (this.state.busy || this.pendingAction != null) return;
    if (this.pausedReview != null) {
      this.set({step: {kind: "wkReview", session: this.pausedReview}});
      return;
    }
    // The queue read is the validation, but it is not made inside a rate-limit wait: WaniKani asked
    // for the pause and firing the read would spend the budget the pause protects. The row says the
    // wait instead, and the tap stays available for when it is over.
    const wait = this.rateLimitWaitSeconds();
    if (wait != null) {
      this.set({step: this.hubStep({reviewFailure: {failure: "RATE_LIMITED", retryAfterSeconds: wait}})});
      return;
    }
    const token = this.beginPending("reviews");
    const request = this.hubRequest;
    void (async () => {
      try {
        await this.enterWaniKaniReview();
      } catch (error) {
        if (request !== this.hubRequest) return;
        this.set({step: this.hubStep({reviewFailure: {
          failure: waniKaniFailureOf(error), retryAfterSeconds: null,
        }})});
      } finally {
        this.endPending(token);
      }
    })();
  }

  /** Reads WaniKani's review queue and enters it. */
  private async enterWaniKaniReview(): Promise<void> {
    const request = this.hubRequest;
    // Answers finished earlier are sent first, so the queue is cut from a server that has heard them.
    await this.syncOutbox(false);
    if (request !== this.hubRequest) return;
    const queue = await WaniKani.reviewQueue();
    if (request !== this.hubRequest) return;
    if (queue.status === "available" || queue.status === "empty") {
      this.lastHub = this.hubStep({reviewFailure: null});
      if (this.state.step.kind === "wkHome") this.set({step: this.lastHub});
    }
    switch (queue.status) {
      case "available":
        if (queue.items.length === 0) {
          await this.finishWaniKani();
          return;
        }
        // The reader's own setting: how many of the due subjects this session takes. A bridge that
        // cannot answer leaves the default, all of the queue, rather than keeping the reader out of
        // their reviews.
        let preferences: WaniKaniReviewPreferences | null = null;
        try {
          preferences = await WaniKani.getReviewPreferences();
        } catch {
          // Defaults stand.
        }
        if (request !== this.hubRequest) return;
        const taken = takeSessionItems(queue.items, preferences?.sessionSize ?? 0);
        try {
          this.autoplayAudio = (await WaniKani.getLessonPreferences()).autoplay === true;
        } catch {
          this.autoplayAudio = false;
        }
        if (request !== this.hubRequest) return;
        this.pausedReview = startWaniKaniSession(taken);
        this.set({ step: { kind: "wkReview", session: this.pausedReview } });
        return;
      case "empty":
        await this.finishWaniKani();
        return;
      case "needsToken":
        this.accountUnavailableInSession("disconnected");
        return;
      case "authRejected":
        this.accountUnavailableInSession("expired");
        return;
      case "failed":
        if (queue.failure === "RATE_LIMITED") this.rememberQueueRateLimit(queue.retryAfterSeconds);
        this.set({step: this.hubStep({reviewFailure: {
          failure: queue.failure, retryAfterSeconds: queue.retryAfterSeconds ?? null,
        }})});
    }
  }

  /**
   * The review queue is finished: back to the hub, with the counts asked of WaniKani again. The read
   * is forced because the queue just changed: a cached answer would show the count the session has
   * already worked off.
   */
  private async finishWaniKani(sessionFinished = false): Promise<void> {
    this.pausedReview = null;
    await this.enterWaniKaniHome({force: true, sessionFinished});
    if (sessionFinished) {
      void triggerLookupProgressSync();
    }
  }

  /**
   * Re-read the local daily budget before starting or resuming any lesson batch. Like the reviews
   * tap, the row action is the reader's own: it shows as that row's pending action, is not made
   * inside a rate-limit wait, and never takes the whole hub's busy state.
   */
  startLessons() {
    if (this.state.busy || this.pendingAction != null) return;
    const token = this.beginPending("lessons");
    const request = this.hubRequest;
    void (async () => {
      try {
        // The daily budget is local account state, not a queue read: it remains available while a
        // queue rate-limit is active and can still prevent an unnecessary queue request.
        const preferences = await WaniKani.getLearningPreferences();
        if (request !== this.hubRequest) return;
        // The on-device lessons state the hub last read (the Apprentice pause, the batch left
        // part-way): local, kept fresh by every hub read and by a change in Settings, so tapping
        // the row costs no extra wait.
        const overview = this.lessonOverview;
        this.set({step: this.hubStep({learningPreferences: preferences,
          learningPreferencesFailed: false, lessonFailure: null})});
        // The goal always exists; what the day already had is what the batch cannot spend.
        const budget = Math.max(0, preferences.dailyLimit - preferences.learnedToday);
        if (budget === 0) return;
        if (this.pausedLesson != null) {
          this.set({step: {kind: "wkLesson", session: this.pausedLesson}});
          return;
        }
        // A batch left part-way before the app was closed comes back first, revalidated against the
        // live queue; one with nothing left waiting falls through to a fresh batch.
        if (overview?.saved != null && await this.resumeSavedLesson(request)) return;
        if (request !== this.hubRequest) return;
        // The Apprentice pause is the reader's own rule, read from the device: no request is spent
        // finding out that lessons are paused.
        if (overview?.paused === true) {
          this.set({step: this.hubStep({lessonFailure: null})});
          return;
        }
        const wait = this.rateLimitWaitSeconds();
        if (wait != null) {
          this.set({step: this.hubStep({lessonFailure: {
            failure: "RATE_LIMITED", retryAfterSeconds: wait,
          }})});
          return;
        }
        await this.enterWaniKaniLessons(budget);
      } catch (error) {
        if (request !== this.hubRequest) return;
        this.set({step: this.hubStep({lessonFailure: {
          failure: waniKaniFailureOf(error), retryAfterSeconds: null,
        }})});
      } finally {
        this.endPending(token);
      }
    })();
  }

  /**
   * Continues the batch left part-way: the saved subjects revalidated against the live lesson queue.
   * True when this call settled the tap (the batch is on screen, or a failure is shown); false when
   * nothing of it is still waiting, so the caller starts a fresh batch instead.
   */
  private async resumeSavedLesson(request: number): Promise<boolean> {
    const result = await WaniKani.resumeLesson();
    if (request !== this.hubRequest) return true;
    switch (result.status) {
      case "ready": {
        const session = restoreLessonSession(result.items, result.progress, result.remaining);
        this.pausedLesson = session;
        this.savedLessonKey = JSON.stringify(savedLessonOf(session));
        // Persist the revalidated place, which may differ from what was saved.
        void WaniKani.saveLessonProgress(savedLessonOf(session)).catch(() => {
          this.savedLessonKey = null;
        });
        this.set({step: {kind: "wkLesson", session}});
        return true;
      }
      case "gone":
        this.clearPausedLesson();
        return false;
      case "needsToken":
        this.accountUnavailableInSession("disconnected");
        return true;
      case "authRejected":
        this.accountUnavailableInSession("expired");
        return true;
      case "failed":
        if (result.failure === "RATE_LIMITED") this.rememberQueueRateLimit(result.retryAfterSeconds);
        this.set({step: this.hubStep({lessonFailure: {
          failure: result.failure, retryAfterSeconds: result.retryAfterSeconds ?? null,
        }})});
        return true;
    }
  }

  /**
   * Reads the lesson queue and enters a batch of it. The batch is the account's own lesson batch size
   * (the native side reads it from WaniKani and arranges the queue so it is not all vocabulary),
   * still capped by [budget], what is left of the day's goal; the rest stay queued for the next one.
   */
  private async enterWaniKaniLessons(budget = LESSON_BATCH_SIZE): Promise<void> {
    const request = this.hubRequest;
    const queue = await WaniKani.lessonsQueue(budget);
    if (request !== this.hubRequest) return;
    if (queue.status === "available" || queue.status === "empty") {
      this.lastHub = this.hubStep({lessonFailure: null, lessonsLocked: false});
      if (this.state.step.kind === "wkHome") this.set({step: this.lastHub});
    }
    switch (queue.status) {
      case "available": {
        if (queue.items.length === 0) {
          await this.enterWaniKaniHome({force: true});
          return;
        }
        const batchSize = Math.max(1, Math.min(queue.batchSize ?? LESSON_BATCH_SIZE, budget));
        const batch = queue.items.slice(0, batchSize);
        const session = startWaniKaniLessonSession(batch, queue.items.length - batch.length);
        // Held from the first moment, so leaving the page mid-batch keeps the reader's place.
        this.pausedLesson = session;
        this.set({ step: { kind: "wkLesson", session } });
        return;
      }
      case "empty":
        this.clearPausedLesson();
        await this.enterWaniKaniHome({force: true});
        return;
      case "locked": {
        // The summary counted lessons WaniKani has but this account cannot start; say so rather than
        // showing a zero the reader would read as "nothing to learn".
        this.set({step: this.hubStep({lessonsLocked: true, lessonFailure: null})});
        return;
      }
      case "needsToken":
        this.accountUnavailableInSession("disconnected");
        return;
      case "authRejected":
        this.accountUnavailableInSession("expired");
        return;
      case "failed":
        if (queue.failure === "RATE_LIMITED") this.rememberQueueRateLimit(queue.retryAfterSeconds);
        this.set({step: this.hubStep({lessonFailure: {
          failure: queue.failure, retryAfterSeconds: queue.retryAfterSeconds ?? null,
        }})});
    }
  }

  /**
   * Connects with [token] and, when it works, lands on the hub. The outcome is returned for the
   * connection screen to say — a rejected token, an unreachable WaniKani — while a working one
   * replaces the screen with the hub, where the reader chooses reviews or new cards.
   */
  async connectWaniKani(token: string): Promise<WaniKaniConnectOutcome> {
    this.setBusy(true);
    try {
      const result = await WaniKani.connect(token);
      if (result.status === "invalidToken") {
        return { status: "invalidToken" };
      }
      // The token may belong to a different account, so everything the shared store still holds —
      // numbers, a rate-limit wait, a read in flight — is dropped before the hub reads it. The
      // reset has to happen here, before the read: the connection screen used to do it after, which
      // let the hub read the account that had just been replaced.
      this.resetWaniKaniAccount();
      resetWaniKaniStats();
      await this.enterWaniKaniHome({force: true});
      void triggerLookupProgressSync();
      return { status: "connected" };
    } catch (error) {
      return { status: "failed", failure: waniKaniFailureOf(error) };
    } finally {
      this.setBusy(false);
    }
  }

  /** One keystroke in the review's answer field; it clears a refusal the last check left. */
  wkEntry(text: string) {
    const step = this.state.step;
    if (step.kind !== "wkReview" || step.session.phase === "submitting") return;
    this.set({
      step: {
        kind: "wkReview",
        session: { ...step.session, entry: text, entryRefused: false, refusalText: null },
      },
    });
  }

  /**
   * Checks the answer on screen. A wrong one is counted against the part, shows the right answer, and
   * asks for it to be typed before the subject moves on, which is WaniKani's own rule. A right one
   * stops with its result on screen — the reader continues with Enter or the footer, and that
   * continue is where the next prompt is asked and the review is sent.
   *
   * A reading that is not kana is not an answer to send at all: it is refused where it stands, counted
   * as nothing and judged against nothing, and the prompt says so until the reader types again.
   *
   * Nothing is submitted here: the review is sent when the reader continues past the subject's last
   * part, and never because a part was merely typed.
   */
  wkCheck() {
    const step = this.state.step;
    if (step.kind !== "wkReview") return;
    const session = step.session;
    if (session.phase !== "answering" || session.entry.trim() === "") return;
    // The field stays editable while the answer is judged, so Enter can arrive again before a
    // reading's native conversion answers. One answer is checked once, or a wrong one is counted
    // twice.
    if (this.state.busy) return;
    const item = session.items[session.index];
    if (item == null) return;

    const typed = session.entry.trim();
    const precheck = precheckAnswer(typed, session.part, item);
    // The shake and the buzz come from the refusal arriving.
    if (precheck.refused) {
      this.set({
        step: {
          kind: "wkReview",
          session: {...session, entryRefused: true, refusalText: precheck.text},
        },
      });
      return;
    }
    const {kana} = precheck;

    this.setBusy(true);
    void (async () => {
      try {
        const {correct, heard, nudge} = kana != null
          ? await judgeReading(kana, item)
          : {correct: meaningMatches(typed, item.meanings), heard: null, nudge: null};
        // The step may have been left while the answer was being read.
        const current = this.state.step;
        if (current.kind !== "wkReview") return;
        const live = current.session;
        if (nudge != null) {
          this.set({
            step: {kind: "wkReview", session: {...live, entryRefused: true, refusalText: nudge}},
          });
          return;
        }
        if (!correct) {
          this.set({
            step: {
              kind: "wkReview",
              session: {
                ...live,
                ...countWrong(live, session.part),
                // The wrong attempt stays on screen, in red, behind its own `reviewed` stop. The card
                // does not change and nothing is submitted: `wkContinue` clears the field for the
                // retry this rule requires, or judges an entry the reader has since edited. The
                // feedback names no correct answer - that stays behind the reader's own Show answer
                // disclosure.
                entry: live.entry,
                // The snapshot that was actually judged, not the live field: the field stays
                // editable while a reading's conversion answers, so `live.entry` may already hold a
                // correction the reader typed during the await.
                reviewedEntry: session.entry,
                checks: live.checks + 1,
                retrying: true,
                phase: "reviewed",
                feedback: { tone: "wrong", text: "Incorrect" },
              },
            },
          });
          return;
        }
        // The optional autoplay: a correct reading of a vocabulary word says the word, in the reader's
        // voice and with the recording of the reading just given. Never a reason to hold the answer.
        if (heard != null && this.autoplayAudio && (item.audios?.length ?? 0) > 0) {
          try {
            void WaniKani.playPronunciation(item.subjectId, heard, item.audios ?? []).catch(() => {});
          } catch {
            // A recording that cannot play is a recording that is not played.
          }
        }
        // A right answer stops on its own card with the answer left in the field, so the keyboard
        // stays up and Enter can continue. The next prompt is not asked until the reader continues.
        this.set({
          step: {
            kind: "wkReview",
            session: {
              ...live,
              reviewedEntry: "",
              checks: live.checks + 1,
              retrying: false,
              phase: "correct",
              feedback: { tone: "right", text: "✓ Correct" },
            },
          },
        });
      } finally {
        this.setBusy(false);
      }
    })();
  }

  /**
   * Continues from either stop. After a wrong answer the field is editable, so the reader may have
   * changed the rejected answer instead of accepting the retry: a changed entry is judged where it
   * stands — the same card, part and recorded wrong count — while an unchanged (or emptied) field is
   * only cleared for the retry WaniKani requires, leaving the wrong count and the answer hint in
   * place. After a right answer it moves to the next prompt — sending the subject's review first when
   * this was the subject's last part, so a subject is reported once, when it is finished.
   */
  wkContinue() {
    const step = this.state.step;
    if (step.kind !== "wkReview") return;
    const session = step.session;
    if (session.phase === "reviewed" && session.retrying) {
      const edited =
        session.entry.trim() !== "" && session.entry.trim() !== session.reviewedEntry.trim();
      if (edited) {
        // Reopen the prompt so the check judges the edited text. `retrying` is left as it stands: the
        // part is still the wrong answer's retry until a check finishes it right, and a correction the
        // check refuses stays one. `wkCheck`'s own busy guard keeps a rapid second Enter from judging
        // or counting it twice. A meaning is judged without awaiting anything, so the screen may never
        // render this reopened state: the verdict's cue comes from `checks` rising, not from the move
        // out of `answering`.
        this.set({
          step: { kind: "wkReview", session: { ...session, phase: "answering" } },
        });
        this.wkCheck();
        return;
      }
      this.set({
        step: {
          kind: "wkReview",
          session: {
            ...session,
            phase: "answering",
            entry: "",
            entryRefused: false,
            refusalText: null,
            reviewedEntry: "",
          },
        },
      });
      return;
    }
    if (session.phase !== "correct") return;
    // The subject is finished when the queue asks nothing more of it. Which part is asked last
    // depends on the lead drawn for it at the start, so the queue itself, not the part on screen, is
    // what says whether another prompt of this subject is still owed.
    if (session.order.slice(session.cursor + 1).some((prompt) => prompt.index === session.index)) {
      this.advanceWaniKani(session, session.doneParts + 1);
      return;
    }
    this.submitWaniKani();
  }

  /**
   * Installs a settled review only when its exact pending object is still retained. A hub visit may
   * change while a write is in flight; the retained session, not that read generation, owns the
   * write's result. Hidden Anki stays untouched, while an open WaniKani hub republishes its resume row.
   */
  private replacePausedReview(previous: WaniKaniSession, next: WaniKaniSession): boolean {
    if (this.pausedReview !== previous) return false;
    this.pausedReview = next;
    const current = this.state.step;
    if (current.kind === "wkReview" && current.session === previous) {
      this.set({step: {kind: "wkReview", session: next}});
    } else if (current.kind === "wkHome") {
      this.set({step: this.hubStep()});
    }
    return true;
  }

  /**
   * Sends the subject's completed review. The pending object is captured verbatim: it prevents a
   * return to the hub from discarding an accepted write, without ever replaying that write.
   */
  private submitWaniKani() {
    const step = this.state.step;
    if (step.kind !== "wkReview") return;
    const session = step.session;
    if (session.phase === "submitting") return;
    const item = session.items[session.index];
    if (item == null) return;
    const pending: WaniKaniSession = {
      ...session,
      phase: "submitting",
      feedback: {tone: "right", text: "✓ Correct"},
      failure: null,
      authRejected: false,
    };
    this.set({step: {kind: "wkReview", session: pending}});
    void (async () => {
      try {
        // The answer is written to the device before anything is sent, and the reader moves on as
        // soon as it is there: the network is the outbox's business, not the prompt's.
        const result = await WaniKani.queueReview(
          item.assignmentId,
          item.subjectId,
          session.incorrectMeaning,
          session.incorrectReading,
          Date.now(),
          item.availableAt
        );
        if (this.pausedReview !== pending) return;
        if (result.status === "queued") {
          this.advanceWaniKani(pending, pending.doneParts + 1);
          void this.syncOutbox(false);
          return;
        }
        const rejected = result.status === "needsToken";
        this.replacePausedReview(pending, {
          ...pending,
          phase: "submitFailed",
          failure: rejected ? null : result.status === "failed" ? result.failure : null,
          authRejected: rejected,
        });
      } catch (error) {
        if (this.pausedReview !== pending) return;
        this.replacePausedReview(pending, {
          ...pending,
          phase: "submitFailed",
          failure: waniKaniFailureOf(error),
          authRejected: false,
        });
      }
    })();
  }

  /**
   * Sends the answers waiting on the device and republishes what is left. Never throws: a failed send
   * leaves the rows, and the hub says how many are waiting. `force` is "Send again".
   */
  private async syncOutbox(force: boolean): Promise<void> {
    try {
      const drained = await WaniKani.drainReviewOutbox(force);
      if (drained.sent > 0) invalidateWaniKaniStats();
      this.outbox = await WaniKani.reviewOutbox();
    } catch {
      try {
        this.outbox = await WaniKani.reviewOutbox();
      } catch {
        return;
      }
    }
    if (this.state.step.kind === "wkHome") this.set({step: this.hubStep()});
  }

  /** The hub's "Send now": tries the waiting answers again, backoff ignored. */
  wkSendWaiting() {
    void this.syncOutbox(true);
  }

  /** The hub's "Dismiss": forgets the list of answers WaniKani refused. */
  wkClearRejected() {
    void WaniKani.clearRejectedReviews().then(() => this.syncOutbox(false), () => undefined);
  }

  /** Sends the failed submission again, from the state the reader left it in. */
  wkRetrySubmit() {
    const step = this.state.step;
    if (step.kind !== "wkReview") return;
    if (step.session.phase !== "submitFailed" || step.session.authRejected) return;
    this.set({
      step: { kind: "wkReview", session: { ...step.session, phase: "answering" } },
    });
    this.submitWaniKani();
  }

  /**
   * Wrap up, or take it back. On, at most `WRAP_UP_SUBJECTS` subjects are left to finish: the one on
   * screen and the half-done ones first (more than that many are all kept), then the next in the
   * queue, and the session ends with its normal summary. Off, the queue is whole again, in its own
   * order, from the prompt on screen. Not offered while an answer is being sent, so it never
   * reshapes a write.
   */
  wkToggleWrapUp() {
    const step = this.state.step;
    if (step.kind !== "wkReview") return;
    const session = step.session;
    if (session.phase === "submitting" || session.phase === "submitFailed") return;
    let next: WaniKaniSession;
    if (!session.wrapUp) {
      const order = wrapUpOrder(session.order, session.cursor);
      next = {...session, wrapUp: true, fullOrder: session.order, order, totalParts: order.length};
    } else {
      const order = restoreOrder(session.fullOrder ?? session.order, session.order, session.cursor);
      next = {...session, wrapUp: false, fullOrder: null, order, totalParts: order.length};
    }
    this.replacePausedReview(session, next);
  }

  /**
   * Settles a finished part into its retained session, navigating only when it is still visible.
   * `doneParts` is the count after this part; the next prompt, and its subject's own wrong counts,
   * come from the order, so a reading is asked where it was scheduled rather than right after its
   * meaning.
   */
  private advanceWaniKani(session: WaniKaniSession, doneParts: number) {
    if (this.pausedReview !== session) return;
    const next = session.cursor + 1;
    if (next >= session.order.length) {
      const visible =
        this.state.step.kind === "wkReview" && this.state.step.session === session;
      this.pausedReview = null;
      if (visible) {
        void this.finishWaniKani(true);
      } else {
        if (this.state.step.kind === "wkHome") {
          this.set({step: this.hubStep()});
        }
        void triggerLookupProgressSync();
      }
      return;
    }
    this.replacePausedReview(session, atPrompt(session, next, doneParts));
  }

  /**
   * Moves one teaching step forward: the next step of this subject, the first step of the next one,
   * or — past the last step of the last one — the quiz, which starts at its own first part. The
   * progress line counts steps, so it moves with each of them rather than with the subject.
   */
  lessonNext() {
    const step = this.state.step;
    if (step.kind !== "wkLesson") return;
    const session = step.session;
    if (session.phase !== "teaching") return;
    const next = teachForward(session.batch, session.teachIndex, session.teachStep);
    if (next === "quiz") {
      const queue = lessonQuizQueue(session.batch);
      // Every teaching step is behind the reader, so the quiz starts at the top of the bar.
      this.set({
        step: {
          kind: "wkLesson",
          session: atLessonPrompt(
            {...session, done: noPartsDone(session.batch), incorrectMeaning: 0, incorrectReading: 0},
            queue,
            teachPartsOf(session.batch)
          ),
        },
      });
      return;
    }
    this.set({
      step: {
        kind: "wkLesson",
        session: {
          ...session,
          teachIndex: next.teachIndex,
          teachStep: next.teachStep,
          doneParts: teachDone(session.batch, next.teachIndex, next.teachStep),
        },
      },
    });
  }

  /**
   * One teaching step back, from the header arrow, the footer's Back or the hardware key alike: the
   * step before a subject's first is the last step of the subject before it. At the very first step
   * there is nothing to step back to and the caller leaves instead, and a quiz is never stepped
   * into — asking to leave it is the question it always was.
   */
  lessonBack() {
    const step = this.state.step;
    if (step.kind !== "wkLesson") return;
    const session = step.session;
    if (session.phase !== "teaching") return;
    const previous = teachBack(session.batch, session.teachIndex, session.teachStep);
    if (previous == null) return;
    this.set({
      step: {
        kind: "wkLesson",
        session: {
          ...session,
          teachIndex: previous.teachIndex,
          teachStep: previous.teachStep,
          doneParts: teachDone(session.batch, previous.teachIndex, previous.teachStep),
        },
      },
    });
  }

  /**
   * One keystroke in the lesson quiz's answer field; it clears a refusal the last check left. A wrong
   * answer being read is held as it was typed: a lesson has no edit-and-recheck.
   */
  lessonEntry(text: string) {
    const step = this.state.step;
    if (step.kind !== "wkLesson") return;
    const {phase} = step.session;
    if (phase === "starting" || phase === "reviewed") return;
    this.set({
      step: {
        kind: "wkLesson",
        session: {...step.session, entry: text, entryRefused: false, refusalText: null},
      },
    });
  }

  /**
   * Checks the lesson answer on screen, with the same refusals, nudges and judgement as a review. A
   * wrong one stops on its card until `lessonContinue`; a right one leaves the queue, and the one that
   * passes a subject's last part sends `PUT /assignments/<id>/start` rather than a review.
   */
  lessonCheck() {
    const step = this.state.step;
    if (step.kind !== "wkLesson") return;
    const session = step.session;
    if (session.phase !== "quizzing" || session.entry.trim() === "") return;
    if (this.state.busy) return;
    const item = session.batch[session.quizIndex];
    if (item == null) return;

    const typed = session.entry.trim();
    const precheck = precheckAnswer(typed, session.part, item);
    const refuse = (live: WaniKaniLessonSession, text: string | null) =>
      this.set({
        step: {kind: "wkLesson", session: {...live, entryRefused: true, refusalText: text}},
      });
    if (precheck.refused) {
      refuse(session, precheck.text);
      return;
    }
    const {kana} = precheck;

    this.setBusy(true);
    void (async () => {
      try {
        const {correct, nudge} = kana != null
          ? await judgeReading(kana, item)
          : {correct: meaningMatches(typed, item.meanings), nudge: null};
        // The step may have been left, or replaced, while the answer was being read.
        const current = this.state.step;
        if (current.kind !== "wkLesson") return;
        const live = current.session;
        if (live.batch !== session.batch || live.turn !== session.turn || live.phase !== "quizzing") {
          return;
        }
        if (nudge != null) {
          refuse(live, nudge);
          return;
        }
        if (!correct) {
          const counted =
            session.part === "reading"
              ? {incorrectReading: live.incorrectReading + 1}
              : {incorrectMeaning: live.incorrectMeaning + 1};
          this.set({
            step: {
              kind: "wkLesson",
              session: {
                ...live,
                ...counted,
                phase: "reviewed",
                // What was judged, not what the field may hold by now.
                entry: session.entry,
                entryRefused: false,
                refusalText: null,
                feedback: {tone: "wrong", text: "Incorrect"},
              },
            },
          });
          return;
        }
        const prompt = live.queue[0];
        if (!finishesSubject(live.batch, live.done, prompt)) {
          this.set({
            step: {
              kind: "wkLesson",
              session: atLessonPrompt(
                {...live, done: withPartDone(live.done, prompt)},
                live.queue.slice(1),
                live.doneParts + 1
              ),
            },
          });
          return;
        }
        this.startWaniKaniLesson();
      } finally {
        this.setBusy(false);
      }
    })();
  }

  /** Leaves a wrong answer's stop: its prompt moves back in the queue and the next one is asked. */
  lessonContinue() {
    const step = this.state.step;
    if (step.kind !== "wkLesson" || step.session.phase !== "reviewed") return;
    const session = step.session;
    this.set({
      step: {
        kind: "wkLesson",
        session: atLessonPrompt(session, requeueMissed(session.queue), session.doneParts),
      },
    });
  }

  /**
   * Installs a settled lesson only if its exact pending object is still retained. A hidden Anki
   * picker never receives a WaniKani write result, while the WaniKani hub immediately sees the
   * updated paused batch.
   */
  private replacePausedLesson(previous: WaniKaniLessonSession, next: WaniKaniLessonSession): boolean {
    if (this.pausedLesson !== previous) return false;
    this.pausedLesson = next;
    const current = this.state.step;
    if (current.kind === "wkLesson" && current.session === previous) {
      this.set({step: {kind: "wkLesson", session: next}});
    } else if (current.kind === "wkHome") {
      this.set({step: this.hubStep()});
    }
    return true;
  }

  /** Starts the quiz-complete subject and settles its result into the session that issued it. */
  private startWaniKaniLesson() {
    const step = this.state.step;
    if (step.kind !== "wkLesson") return;
    const session = step.session;
    if (session.phase === "starting") return;
    const item = session.batch[session.quizIndex];
    if (item == null) return;
    const pending: WaniKaniLessonSession = {
      ...session,
      phase: "starting",
      feedback: {tone: "right", text: "✓ Correct"},
      failure: null,
      authRejected: false,
    };
    this.set({step: {kind: "wkLesson", session: pending}});
    void (async () => {
      try {
        const result = await WaniKani.startLesson(item.assignmentId);
        if (this.pausedLesson !== pending) return;
        if (result.status === "started") {
          invalidateWaniKaniStats();
          this.advanceLesson(pending);
          return;
        }
        if (result.status === "dailyLimitReached") {
          const paused = {...pending, phase: "quizzing" as const};
          this.pausedLesson = paused;
          this.persistLesson(paused);
          const current = this.state.step;
          if (
            (current.kind === "wkLesson" && current.session === pending) ||
            current.kind === "wkHome"
          ) {
            this.set({step: this.hubStep({learningPreferences: {
              dailyLimit: result.dailyLimit, learnedToday: result.learnedToday,
            }})});
          }
          return;
        }
        const rejected = result.status === "authRejected" || result.status === "needsToken";
        this.replacePausedLesson(pending, {
          ...pending,
          phase: "startFailed",
          failure: rejected ? null : result.status === "failed" ? result.failure : null,
          authRejected: rejected,
        });
      } catch (error) {
        if (this.pausedLesson !== pending) return;
        this.replacePausedLesson(pending, {
          ...pending,
          phase: "startFailed",
          failure: waniKaniFailureOf(error),
          authRejected: false,
        });
      }
    })();
  }

  /** Sends the failed lesson start again, from the state the reader left it in. */
  lessonRetrySubmit() {
    const step = this.state.step;
    if (step.kind !== "wkLesson") return;
    if (step.session.phase !== "startFailed" || step.session.authRejected) return;
    this.set({ step: { kind: "wkLesson", session: { ...step.session, phase: "quizzing" } } });
    this.startWaniKaniLesson();
  }

  /** Settles an accepted lesson into its retained batch, navigating only when it is still visible. */
  private advanceLesson(session: WaniKaniLessonSession) {
    if (this.pausedLesson !== session) return;
    const queue = session.queue.slice(1);
    if (queue.length === 0) {
      const visible =
        this.state.step.kind === "wkLesson" && this.state.step.session === session;
      this.clearPausedLesson();
      if (visible) {
        void this.enterWaniKaniHome({force: true, sessionFinished: true});
      } else if (this.state.step.kind === "wkHome") {
        this.set({step: this.hubStep()});
      }
      void triggerLookupProgressSync();
      return;
    }
    // The part on screen was just finished; the others were counted as the screen moved off them.
    this.replacePausedLesson(
      session,
      atLessonPrompt(
        {...session, done: withPartDone(session.done, session.queue[0])},
        queue,
        session.doneParts + 1
      )
    );
  }

  /** The read that failed, made again from the step the reader is on. */
  retryWaniKani() {
    const step = this.state.step;
    if (step.kind !== "wkFailed") return;
    const target = step.retry;
    this.ifIdle(() => {
      this.setBusy(true);
      void (async () => {
        try {
          if (target === "reviews") await this.enterWaniKaniReview();
          else if (target === "lessons") await this.enterWaniKaniLessons();
          else await this.enterWaniKaniHome({force: true});
        } catch (error) {
          this.set({
            step: {
              kind: "wkFailed",
              failure: waniKaniFailureOf(error),
              retryAfterSeconds: null,
              retry: target,
            },
          });
        } finally {
          this.setBusy(false);
        }
      })();
    });
  }

  /** Reset the progress baseline when starting a fresh deck. */
  startDeck(deck: AnkiDeckResult) {
    if (deck.newCount + deck.learnCount + deck.reviewCount <= 0) return;
    this.ifIdle(() => {
      this.forgetUndo();
      this.initialTotal = null;
      this.set({ deck });
      this.nextCard(undefined, true);
    });
  }

  changeDeck() {
    this.ifIdle(() => {
      this.initialTotal = null;
      this.set({ deck: null });
      this.openDecks();
    });
  }

  retry() {
    this.ifIdle(() => {
      if (this.state.deck == null) this.openDecks();
      else this.nextCard(undefined, true);
    });
  }

  /** Reveals the answer of the card on screen. */
  reveal() {
    const { step } = this.state;
    if (step.kind !== "session") return;
    this.set({ step: { ...step, revealed: true } });
  }

  /**
   * Rates `session`'s card. The rating is held on the device, not sent, so it can be undone.
   * Guarded: a card is rated once, never twice.
   */
  grade(session: Extract<ReviewStep, { kind: "session" }>, ease: number) {
    if (this.state.busy) return;
    this.setBusy(true);
    void (async () => {
      const taken = Date.now() - session.startedAt;
      try {
        const outcome = await Anki.grade(session.token, ease, taken);
        this.trimHeld(outcome.flushedThrough);
        if (outcome.result === "held") {
          this.held.push({
            seq: outcome.seq,
            card: session.card,
          });
          this.set({ canUndo: true });
          this.armIdleFlush();
        }
        this.nextCard();
      } catch (error) {
        // Nothing was written down, so the card is still unrated.
        this.set({
          step: { kind: "failed", ...failureOf(error), unsent: this.held.length },
        });
        this.setBusy(false);
      }
    })();
  }

  /**
   * Buries, suspends or deletes `session`'s card in AnkiDroid and moves on to the next one. Unlike a
   * rating this is not held, so undo does not bring the card back.
   */
  cardAction(session: Extract<ReviewStep, { kind: "session" }>, action: Anki.CardAction) {
    const { step } = this.state;
    if (this.state.busy || step.kind !== "session" || step.token !== session.token) return;
    this.setBusy(true);
    void (async () => {
      try {
        const outcome = await Anki.cardAction(session.token, action);
        this.trimHeld(outcome.flushedThrough);
        if (outcome.result === "done") {
          if (action === "delete") {
            this.held = this.held.filter(
              (entry) => entry.card.noteId !== session.card.noteId
            );
            this.set({ canUndo: this.held.length > 0 });
          }
          if (this.held.length === 0) void loadAnkiDecks(true);
        }
        this.nextCard();
      } catch (error) {
        this.set({
          step: { kind: "failed", ...failureOf(error), unsent: this.held.length },
        });
        this.setBusy(false);
      }
    })();
  }

  /** Discards the newest held rating and shows its card's question again, a finished deck's too. */
  undo() {
    const { step } = this.state;
    if (this.state.busy || (step.kind !== "session" && step.kind !== "done") ||
        this.held.length === 0) return;
    this.set({ busy: true, undoing: true });
    this.collapseDetails();
    void (async () => {
      try {
        const outcome = await Anki.undo();
        this.trimHeld(outcome.flushedThrough);
        if (outcome.kind === "nothing") {
          this.forgetUndo();
          this.set({ busy: false, undoing: false });
          return;
        }
        const index = this.held.findIndex((entry) => entry.seq === outcome.seq);
        const snapshot = this.held[index];
        if (snapshot == null) {
          this.forgetUndo();
          this.set({ undoing: false });
          this.nextCard();
          return;
        }
        this.held = this.held.slice(0, index);
        const remaining = outcome.remaining ?? null;
        if (remaining != null) {
          this.initialTotal =
            this.initialTotal == null ? remaining : Math.max(this.initialTotal, remaining);
        }
        this.set({
          busy: false,
          undoing: false,
          canUndo: this.held.length > 0,
          step: {
            kind: "session",
            card: snapshot.card,
            token: outcome.token,
            buttonLabels: outcome.buttonLabels,
            mediaFiles: outcome.mediaFiles,
            startedAt: Date.now(),
            revealed: false,
            remaining,
            initialTotal: this.initialTotal,
            reviewButtons: this.reviewButtons,
          },
        });
        this.armIdleFlush();
      } catch (error) {
        this.set({
          busy: false,
          undoing: false,
          step: { kind: "failed", ...failureOf(error), unsent: this.held.length },
        });
      }
    })();
  }

  /** Drops the mirrored ratings that have left the buffer; true when any had. */
  private trimHeld(flushedThrough: number): boolean {
    const left = this.held.filter((entry) => entry.seq > flushedThrough);
    if (left.length === this.held.length) return false;
    this.held = left;
    this.set({ canUndo: left.length > 0 });
    return true;
  }

  /** Ends the chance to undo: the ratings left, if any, stay held by the bridge until sent. */
  private forgetUndo() {
    this.cancelIdleFlush();
    this.held = [];
    if (this.state.canUndo) this.set({ canUndo: false });
  }

  private async sendHeld(refreshDecks = true): Promise<void> {
    this.cancelIdleFlush();
    try {
      const { flushedThrough } = await Anki.flush();
      this.trimHeld(flushedThrough);
    } catch (error) {
      this.trimHeld(heldInfoOf(error).flushedThrough);
      throw error;
    }
    if (refreshDecks) void loadAnkiDecks(true);
  }

  private cancelIdleFlush() {
    if (this.idleFlush != null) clearTimeout(this.idleFlush);
    this.idleFlush = null;
  }

  /** Restarts the wait after which a reader who has stopped rating has their ratings sent. */
  private armIdleFlush() {
    this.cancelIdleFlush();
    this.idleFlush = setTimeout(() => {
      this.idleFlush = null;
      void this.sendHeld().catch((error) => {
        const { kind } = this.state.step;
        if (this.state.busy || (kind !== "session" && kind !== "done")) return;
        this.set({
          step: { kind: "failed", ...failureOf(error), unsent: heldInfoOf(error).unsent },
        });
      });
    }, HELD_IDLE_FLUSH_MS);
  }

  /** Toggles the inline details: the open word closes them, another one swaps them, and the kanji
   *  and radical under them go back with either. */
  toggleVocabulary(word: string) {
    const open = this.state.expandedVocabulary !== word ? word : null;
    this.set({ expandedVocabulary: open, expandedKanji: null, expandedRadical: null });
  }

  /** Toggles the inline details: the open kanji closes them, another one swaps them, and the
   *  radical under them and any vocabulary page go back with either. */
  toggleKanji(character: string) {
    const open = this.state.expandedKanji !== character ? character : null;
    this.set({ expandedVocabulary: null, expandedKanji: open, expandedRadical: null });
  }

  /** Toggles one radical inside the open details. */
  toggleRadical(id: number) {
    this.set({
      expandedRadical: this.state.expandedRadical !== id ? id : null,
    });
  }

  /** Closes the inline details from the panel's own control. */
  closeDetails() {
    this.set({ expandedVocabulary: null, expandedKanji: null, expandedRadical: null });
  }

  /**
   * The app went to the background, or the page was left: the time away is not answer time, and the
   * held ratings are sent now, while the process is still sure to be running.
   */
  onPaused() {
    const inSession = this.state.step.kind === "session";
    if (inSession) this.pausedAt = Date.now();
    // A failure keeps them held; coming back to the session tries again and says so.
    if (inSession || this.held.length > 0) void this.sendHeld().catch(() => {});
  }

  /**
   * The app came back: the card on screen may no longer be the one AnkiDroid would hand out —
   * it may have been answered in AnkiDroid meanwhile — so the queue is read again instead of
   * grading a stale card. Nothing is ever re-sent on its own, and the time spent away is
   * shifted out of the answered-in time.
   *
   * `requeue` is false when the reader is only coming back from a detour this app opened —
   * WaniKani's settings page, whose Get a token hands them to the browser. Nothing outside Gaten
   * could have answered the card, and the reader must land back on the answer they left, with the
   * reference they had open, so the queue is not read again and nothing on screen is collapsed;
   * the time away is still not answer time, so only the session's clock is settled.
   */
  onResumed(requeue = true) {
    const away = this.pausedAt != null
      ? Math.max(0, Date.now() - this.pausedAt)
      : null;
    this.pausedAt = null;
    if (this.state.busy) return;
    const { step } = this.state;
    if (step.kind === "blocked" &&
        (step.failure === "NOT_INSTALLED" || step.failure === "NOT_SET_UP")) {
      // Installing or setting up AnkiDroid happens outside Gaten; recheck when the reader returns.
      this.openAnki();
      return;
    }
    if (step.kind === "decks") {
      this.openDecks();
      return;
    }
    if (step.kind === "wkHome") {
      // A queue-specific wait is not stored by the shared summary reader. Do not use foregrounding
      // to bypass it with a new stats request; the existing row failure continues to name the wait.
      if (this.rateLimitWaitSeconds() != null) return;
      // Both the counts and the local budget, as the hub opens with: the queues move on while the
      // app is away, and the budget is the reader's own day, which may have rolled over.
      void this.refreshWaniKaniHub();
      return;
    }
    if (step.kind !== "session") return;
    if (!requeue) {
      // The detour: the same card, the side it was on and the reference under it all stay put.
      if (away != null && away > 0) {
        this.set({ step: { ...step, startedAt: step.startedAt + away } });
      }
      return;
    }
    this.nextCard(
      { ...step, startedAt: step.startedAt + (away ?? 0) },
      true
    );
  }

  /** Refresh the queue and its count together. Preserve a resumed card's timer and revealed side
   * when AnkiDroid returns the same card after sending pending ratings. */
  private nextCard(
    keep?: Extract<ReviewStep, { kind: "session" }>,
    sendFirst = false
  ) {
    const deck = this.state.deck;
    if (deck == null) return;
    this.setBusy(true);
    this.collapseDetails();
    void (async () => {
      try {
        if (sendFirst) await this.sendHeld();
        const queue = await Anki.nextCard(deck.id);
        if (this.trimHeld(queue.flushedThrough) && this.held.length === 0) void loadAnkiDecks(true);
        if (queue.kind === "empty") {
          this.set({ step: { kind: "done", deckName: deck.name } });
        } else {
          const [card, preferences] = await Promise.all([
            Anki.card(queue.noteId, queue.ord),
            Anki.getPreferences().catch(() => null),
          ]);
          this.reviewButtons = preferences?.reviewButtons ?? "FOUR_BUTTONS";
          const same =
            keep != null &&
            keep.card.noteId === card.noteId &&
            keep.card.ord === card.ord
              ? keep
              : null;
          const remaining = queue.remaining ?? null;
          if (remaining != null) {
            this.initialTotal =
              this.initialTotal == null ? remaining : Math.max(this.initialTotal, remaining);
          }
          this.set({
            step: {
              kind: "session",
              card: toReviewCard(card, preferences),
              token: queue.token,
              buttonLabels: queue.buttonLabels,
              mediaFiles: queue.mediaFiles,
              startedAt: same?.startedAt ?? Date.now(),
              revealed: same?.revealed === true,
              remaining,
              initialTotal: this.initialTotal,
              reviewButtons: this.reviewButtons,
            },
          });
        }
      } catch (error) {
        const { unsent, flushedThrough } = heldInfoOf(error);
        this.trimHeld(flushedThrough);
        this.set({
          step: { kind: "failed", ...failureOf(error), unsent },
        });
      } finally {
        this.setBusy(false);
      }
    })();
  }
}

function toReviewCard(
  card: AnkiCardResult,
  preferences: AnkiPreferencesResult | null
): ReviewCard {
  const answerFields = answerFieldsFor(card, preferences);
  return {
    noteId: card.noteId,
    modelId: card.modelId,
    ord: card.ord,
    deckName: card.deckName,
    question: card.question,
    answer: card.answer,
    css: card.css,
    fieldNames: card.fieldNames,
    fields: card.fields,
    answerFields,
    sentenceCard: sentenceCardFor(card, preferences),
    kanjiSource: kanjiSourceFor(card, preferences, answerFields),
    exampleSentence: exampleSentenceFor(card),
    typedAnswer: card.typedAnswer,
  };
}

/**
 * The sentence Gaten's own note type stored for the word. Card-only media and the note author's
 * `GRAYLINE_MARKER` separator are dropped; everything else is the reader's own text, read offline.
 */
function exampleSentenceFor(card: AnkiCardResult): string | null {
  const index = card.fieldNames.indexOf("Sentence");
  if (index === -1) return null;
  const raw = card.fields[index]
    ?.replace(/\[(?:sound|anki:play):[^\]]*\]/g, "")
    .replace(/<\/?b>/gi, "")
    .replace(/GRAYLINE_MARKER/g, " ")
    .trim() ?? "";
  return raw === "" ? null : raw;
}

export function answerFieldsFor(
  card: AnkiCardResult,
  preferences: AnkiPreferencesResult | null
): ReviewCard["answerFields"] {
  if (card.fieldNames.length !== card.fields.length) return null;

  const isSixFieldGaten = isGatenSixFieldSchema(card.fieldNames);
  const isLegacyGaten = isGatenLegacySchema(card.fieldNames);

  let sources: string[] | null = null;
  if (
    preferences?.modelId === card.modelId &&
    preferences.validationError == null &&
    preferences.modelFields.length === card.fieldNames.length &&
    preferences.fieldSources.length === card.fieldNames.length &&
    preferences.modelFields.every((name, index) => name === card.fieldNames[index])
  ) {
    sources = preferences.fieldSources;
  } else if (preferences?.modelId == null && (isLegacyGaten || isSixFieldGaten)) {
    sources = card.fieldNames.map((name) => name.toUpperCase());
  }
  if (sources == null) return null;

  const hasImage = sources.some(
    (source, index) => source === "IMAGE" && (card.fields[index]?.trim() ?? "") !== ""
  );
  if (hasImage) return null;

  if (preferences?.modelId == null && isSixFieldGaten) {
    const hasSentenceOrFront = sources.some(
      (source, index) =>
        (source === "SENTENCE" || source === "SENTENCEFRONT") &&
        (card.fields[index]?.trim() ?? "") !== ""
    );
    if (hasSentenceOrFront) return null;
  }

  const values: Record<string, string> = {
    EXPRESSION: "",
    READING: "",
    MEANING: "",
  };
  sources.forEach((source, index) => {
    if (values[source] === "" && card.fields[index]?.trim() !== "") {
      values[source] = card.fields[index] ?? "";
    }
  });
  const expression = values.EXPRESSION;
  const reading = values.READING;
  const meaning = values.MEANING;
  if (!expression.trim() || !reading.trim() || !meaning.trim()) return null;

  const isGatenSchema =
    preferences?.modelId == null &&
    (card.fieldNames.length === 3 ||
      card.fieldNames.length === 4 ||
      card.fieldNames.length === 6);
  if (hasUnsupportedFieldMarkup(expression) || hasUnsupportedFieldMarkup(reading)) return null;
  if (isGatenSchema) {
    if (hasUnsupportedFieldMarkup(meaning, true)) return null;
  } else if (hasUnsupportedFieldMarkup(meaning)) {
    return null;
  }
  return {expression, reading, meaning};
}

/** The app's one review session state, outside any component. */
export const reviewStore = new ReviewStore();
