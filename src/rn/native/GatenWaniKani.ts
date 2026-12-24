/**
 * The WaniKani bridge: the token's state, the content behind a tapped character, and the account's own
 * numbers for the analytics dashboard.
 *
 * Everything is resolved on the Kotlin side, from the same repository the Compose detail screen
 * used — the token and the cache stay where they always were, and the token never crosses this
 * boundary in either direction. Rejections carry the failure's own name as the error code:
 * `WK_OFFLINE`, `WK_TIMEOUT`, `WK_RATE_LIMITED`, `WK_SERVER`, `WK_TOO_LARGE`, `WK_MALFORMED`,
 * `WK_STORAGE`. The stats reads are the exception: a failure there is one of their own answers
 * (`status: "failed"`), because the dashboard shows it beside the numbers it already has.
 */
import { NativeModules } from "react-native";
import type { LookupProgressAnswer, LookupProgressRequest } from "../ui/wanikani/lookupProgressModel";

/** What checking a token answered. */
export type WaniKaniConnectionResult =
  | {
      status: "connected";
      /** The highest subject level the account may be shown: 3 free, 60 paid. */
      maxLevelGranted: number;
    }
  | { status: "invalidToken" };

/** One subject as the screens render it: a kanji, a radical or a vocabulary word. */
export type WaniKaniSubject = KanjiSubject | RadicalSubject | VocabularySubject;

export interface WaniKaniComponent {
  id: number;
  /** Null when the component is not cached yet; the chip still knows what to look up. */
  character: string | null;
  name: string | null;
}

export interface KanjiSubject {
  kind: "kanji";
  id: number;
  character: string;
  level: number;
  onyomi: string[];
  kunyomi: string[];
  /** The radicals the kanji is built from, in WaniKani's order. */
  components: WaniKaniComponent[];
  meanings: string[];
  primaryMeaning: string;
  meaningMnemonic: string;
  readingMnemonic: string;
  documentUrl?: string;
}

export interface RadicalSubject {
  kind: "radical";
  id: number;
  /** Null when the radical exists only as an image. */
  character: string | null;
  level: number;
  meanings: string[];
  primaryMeaning: string;
  meaningMnemonic: string;
  /** The radical's image as raw SVG text, ready for a locked-down WebView. */
  svg?: string;
  documentUrl?: string;
}

export interface VocabularySubject {
  kind: "vocabulary";
  id: number;
  /** `vocabulary` or `kana_vocabulary`, as WaniKani names the subject. */
  type: "vocabulary" | "kana_vocabulary";
  characters: string;
  level: number;
  /** Accepted readings, folded to hiragana, primary first; empty for kana vocabulary. */
  readings: string[];
  partsOfSpeech: string[];
  /** The kanji this word is built from, in WaniKani's order. */
  components: WaniKaniComponent[];
  meanings: string[];
  primaryMeaning: string;
  meaningMnemonic: string;
  readingMnemonic: string;
  contextSentences: WaniKaniContextSentence[];
  audios: WaniKaniAudio[];
  documentUrl?: string;
}

/** What a tap answered. The failure-shaped states reject; these are answers, not errors. */
export type WaniKaniLookupResult =
  | {
      status: "available";
      subject: WaniKaniSubject;
      /** True when the answer came from the local cache. */
      cached: boolean;
      /** True when the refresh that was asked for failed and the cache answered instead. */
      stale: boolean;
      /** Set when the answer could not be saved: the content is for this session only. */
      cacheFailure?: WaniKaniFailure;
    }
  | { status: "noEntry" }
  | { status: "restricted" }
  | { status: "needsToken" }
  | { status: "authRejected" };

export type WaniKaniFailure =
  | "OFFLINE"
  | "TIMEOUT"
  | "RATE_LIMITED"
  | "SERVER"
  | "TOO_LARGE"
  | "MALFORMED"
  | "STORAGE";

/**
 * How the account's answers have gone: the cumulative accuracy of its readings and its meanings, and
 * the subjects it gets wrong most often.
 *
 * Cumulative means exactly that. WaniKani keeps a running total per subject rather than a log of
 * answers, so neither accuracy is date-scoped — there is no week, no month and no trend to draw, and
 * nothing here pretends there is. Each subject's `attempts` is the sample its percentage was taken
 * over, so a subject answered five times is never read like one answered five hundred.
 */
export interface WaniKaniRecall {
  /** The readings: how many were right, out of how many times a reading was asked at all. */
  reading: {correct: number; total: number} | null;
  /** The meanings, counted the same way and over the same reviews. */
  meaning: {correct: number; total: number} | null;
  /**
   * The same accuracy per kind of subject, always all three and always in this order: `radical`,
   * `kanji`, `vocabulary` — with kana vocabulary counted as vocabulary, because the split only says
   * which vocabulary is written in kana. `correct` and `total` are sums of the account's own answer
   * counts, never averages of per-subject percentages, so a kind the account has never answered is a
   * zero row rather than a missing one. Null only when the stored section carries no such rows.
   */
  bySubject: {key: string; label: string; correct: number; total: number}[] | null;
  /** The worst three subjects with a sample worth ranking, weakest first. */
  difficult: {
    subjectId: number;
    /** The character WaniKani shows for it; null when it has none — a radical that is only an image. */
    characters: string | null;
    /** That subject's cumulative accuracy, 0 through 100. */
    percentage: number;
    /** Every answer to it so far, reading and meaning together: the sample behind `percentage`. */
    attempts: number;
  }[];
}

/** The account's own numbers, as the dashboard reads them: one snapshot, no history and no estimates. */
export interface WaniKaniStatsSnapshot {
  /** The account's WaniKani username, which is what the dashboard calls the source of these numbers. */
  username: string;
  /** The level the reader is on. */
  level: number;
  /** What the subscription covers: 3 for a free account, 60 for a paid one — the API's own values. */
  maxLevelGranted: number;
  /** `free`, `recurring`, `lifetime` or `unknown`, as WaniKani reports it. */
  subscriptionType: string;
  /** Reviews available in the current hour — the first bucket of the summary. */
  dueNow: number;
  /** Subjects available for lessons now — the first lessons bucket of the summary. */
  lessonsNow: number;
  /** Epoch milliseconds of the next review, or null when the account has none scheduled. */
  nextReviewAt: number | null;
  /** The next 24 hours by the hour: 25 buckets, the first being the current one. */
  forecast: {availableAt: number; count: number}[];
  /** The SRS spread, one entry per bucket, labelled as WaniKani's own guide names the stages. */
  stages: {key: string; label: string; count: number}[];
  /**
   * The cumulative accuracy behind the Recall section, or null when that read could not be made at
   * all — the numbers above are the account's own either way, so a missing section invalidates none
   * of them, and a section whose sides are null means the account has simply never been asked.
   */
  recall: WaniKaniRecall | null;
  /**
   * Every attempt the account has made at a level, oldest first, or null when that read could not be
   * made at all. A level reached, reset out of and reached again is two rows — each keeps its own
   * `id`, and the attempt the reset left behind carries `abandonedAt` — so nothing here assumes sixty
   * rows, and an account that has never started a level's first lesson answers with an empty list
   * rather than a null: a history of nothing is not a missing history.
   */
  levelHistory: {
    /** WaniKani's own id for this attempt, which tells two attempts at one level apart. */
    id: number;
    level: number;
    /** Epoch milliseconds the level's first lesson was started, or null. */
    startedAt: number | null;
    /** Epoch milliseconds at least 90% of the level's kanji were passed, or null. */
    passedAt: number | null;
    /** Epoch milliseconds the level was abandoned (a reset), or null when it was not. */
    abandonedAt: number | null;
  }[] | null;
  /** Epoch milliseconds when this snapshot was read from WaniKani. */
  fetchedAt: number;
}

/** What a stats read answered: numbers, or the one thing that is missing. */
export type WaniKaniStatsResult =
  | {
      status: "available";
      snapshot: WaniKaniStatsSnapshot;
      /** True when the numbers came from the on-device snapshot rather than a fresh read. */
      cached: boolean;
      /** True when a refresh was attempted and failed: these are the last complete numbers. */
      stale: boolean;
      /** Why a refresh failed, when one did — a note beside the numbers, never instead of them. */
      failure?: WaniKaniFailure;
      /** Seconds WaniKani asked us to wait before asking again (a rate limit). */
      retryAfterSeconds?: number;
      /** Set when the snapshot could not be written: these numbers are for this session only. */
      cacheFailure?: WaniKaniFailure;
    }
  | {status: "needsToken"}
  | {status: "authRejected"}
  | {status: "failed"; failure: WaniKaniFailure; retryAfterSeconds?: number};

/**
 * One subject of the review queue, with what its answer is judged against. The answers come from the
 * subject itself: every meaning WaniKani accepts (its own `meanings` and the whitelisted auxiliary
 * ones) and every reading it accepts, folded to hiragana. Readings are empty for the subjects WaniKani
 * does not quiz on a reading — radicals and kana vocabulary — which is what makes those prompts
 * meaning-only.
 */
export interface WaniKaniReviewItem {
  /** WaniKani's subject id, which is what a completed review is submitted for. */
  subjectId: number;
  type: "radical" | "kanji" | "vocabulary" | "kana_vocabulary";
  /** The characters to prompt with; null for a radical that exists only as an image. */
  characters: string | null;
  /** Every meaning WaniKani accepts, the primary one first. */
  meanings: string[];
  /** The meaning WaniKani marks primary: what a wrong answer is corrected with. */
  primaryMeaning: string;
  /** Every reading WaniKani accepts, in hiragana, the primary one first. Empty when none is quizzed. */
  readings: string[];
  /** The primary reading, or null when the subject is not quizzed on one. */
  primaryReading: string | null;
  /** WaniKani's level for the subject, shown beside its type; 0 when the payload omitted it. */
  level: number;
  /** The subject's meaning mnemonic, or empty when WaniKani gives none. */
  meaningMnemonic: string;
  /** The subject's reading mnemonic, or empty when WaniKani gives none. */
  readingMnemonic: string;
  /** Example sentences for a vocabulary subject; empty for the kinds WaniKani gives none. */
  contextSentences: WaniKaniContextSentence[];
  /** The assignment a finished review is queued and sent for. */
  assignmentId: number;
  /** When the assignment came up, epoch milliseconds; 0 when unknown. */
  availableAt: number;
  /** The `type` of the primary accepted reading (`onyomi`, `kunyomi`, `nanori`), or null. */
  readingType?: string | null;
  /** Listed readings WaniKani does not accept, in hiragana: the near misses a nudge can name. */
  otherReadings?: WaniKaniReadingHint[];
  /** The recordings WaniKani has for a vocabulary word; empty for every other kind. */
  audios?: WaniKaniAudio[];
}

/**
 * One recording of a vocabulary word: where it lives (an allow-listed WaniKani file host, fetched
 * with no token), what it is encoded as, which voice it is and which reading it says in hiragana.
 * The native side chooses between them by the reader's voice setting, so JS only passes them back.
 */
export interface WaniKaniAudio {
  url: string;
  contentType: string;
  gender?: "female" | "male";
  pronunciation?: string;
}

/** A listed reading a review does not accept, and what kind it is. */
export interface WaniKaniReadingHint {
  reading: string;
  type: string;
}

/** What the queue answered: the subjects due now, or the one thing that is missing. */
export type WaniKaniReviewQueueResult =
  | {
      status: "available";
      items: WaniKaniReviewItem[];
      /** True when the sync could not be made and the on-device copy of the assignments answered. */
      offline?: boolean;
    }
  | { status: "empty" }
  | { status: "needsToken" }
  | { status: "authRejected" }
  | { status: "failed"; failure: WaniKaniFailure; retryAfterSeconds?: number };

/** What submitting one completed review answered. */
export type WaniKaniReviewSubmissionResult =
  | { status: "accepted" }
  | { status: "needsToken" }
  | { status: "authRejected" }
  | { status: "failed"; failure: WaniKaniFailure; retryAfterSeconds?: number };

/** What writing a finished review to the on-device outbox answered. */
export type WaniKaniQueueReviewResult =
  | { status: "queued"; pending: number }
  | { status: "needsToken" }
  | { status: "failed"; failure: WaniKaniFailure };

/** What one pass over the outbox did. */
export interface WaniKaniOutboxDrainResult {
  status: "idle" | "drained" | "waiting" | "authRejected" | "failed" | "needsToken";
  sent: number;
  pending: number;
  rejected: number;
  failure?: WaniKaniFailure;
  retryAfterSeconds?: number;
}

/** A review WaniKani refused for good, kept until the reader clears it. */
export interface WaniKaniRejectedReview {
  assignmentId: number;
  subjectId: number;
  completedAt: number;
  message: string;
}

/** What the outbox holds right now. */
export interface WaniKaniOutboxState {
  pending: number;
  authRejected: boolean;
  lastError: string | null;
  rejected: WaniKaniRejectedReview[];
}

/** How one subject stands on the account, from the on-device assignment copy. */
export interface WaniKaniSubjectStatus {
  subjectId: number;
  /** False when the account has no assignment for it in the copy. */
  tracked: boolean;
  /** 0 (lesson not done) to 9 (burned). */
  srsStage: number;
  unlocked: boolean;
  started: boolean;
  passed: boolean;
  burned: boolean;
}

/** The on-device ledger of accepted reviews. */
export interface WaniKaniLedgerSummary {
  total: number;
  /** Reviews per local calendar day, oldest first. */
  perDay: { date: string; count: number }[];
  /** Reviews credited at or before this (epoch ms) may be missing: the cap cut them. */
  truncatedThrough: number | null;
  dropped: number;
}

/** One sentence a vocabulary lesson is taught with: the Japanese, and its English. */
export interface WaniKaniContextSentence {
  japanese: string;
  english: string;
}

/** One vocabulary word a kanji lesson is taught with: the word, its reading and its meaning. */
export interface WaniKaniRelatedWord {
  characters: string;
  reading?: string;
  meaning: string;
}

/**
 * One subject waiting to be learned, as the teach screen draws it and the quiz judges it. The answers
 * are built exactly as [WaniKaniReviewItem]'s are — accepted meanings (whitelist included), readings
 * folded to hiragana — so the lesson quiz and the review quiz compare answers the same way.
 *
 * `assignmentId` is what finishing the subject sends (`PUT /assignments/<id>/start`); `subjectId` is
 * the content's own id, which the teach screen uses to draw an image-only radical.
 */
export interface WaniKaniLessonItem {
  assignmentId: number;
  subjectId: number;
  type: "radical" | "kanji" | "vocabulary" | "kana_vocabulary";
  /** The characters to teach with; null for a radical that exists only as an image. */
  characters: string | null;
  level: number;
  /** Every meaning the quiz accepts, the primary one first. Never empty. */
  meanings: string[];
  /** The meaning WaniKani marks primary: what the subject is taught as. */
  primaryMeaning: string;
  /** Every reading the quiz accepts, in hiragana. Empty when none is quizzed. */
  readings: string[];
  /** The primary reading, or null when the subject is not quizzed on one. */
  primaryReading: string | null;
  readingMnemonic: string;
  meaningMnemonic: string;
  /** The subjects this one is built from; only the ids are guaranteed. */
  components: WaniKaniComponent[];
  /** Example sentences for a vocabulary subject; empty for the kinds WaniKani gives none. */
  contextSentences: WaniKaniContextSentence[];
  /** For a kanji lesson: up to five vocabulary words it appears in, lowest level first; empty otherwise. */
  relatedWords: WaniKaniRelatedWord[];
  documentUrl?: string;
  /** The recordings WaniKani has for a vocabulary word; empty for every other kind. */
  audios?: WaniKaniAudio[];
  /** The `type` of the primary accepted reading (`onyomi`, `kunyomi`, `nanori`), or null. */
  readingType?: string | null;
  /** Listed readings WaniKani does not accept, in hiragana: the near misses a nudge can name. */
  otherReadings?: WaniKaniReadingHint[];
}

/** What the lesson queue answered: the subjects waiting to be learned, or the one thing missing. */
export type WaniKaniLessonQueueResult =
  | {
      status: "available";
      items: WaniKaniLessonItem[];
      /**
       * How many of `items`, from the front, make up this batch: the account's own lesson batch size
       * capped by the day's budget. The items are already arranged so those hold a radical or kanji
       * when the queue has one.
       */
      batchSize?: number;
    }
  | { status: "empty" }
  /** WaniKani has lessons, but every one is above what this account's level or plan grants. */
  | { status: "locked" }
  | { status: "needsToken" }
  | { status: "authRejected" }
  | { status: "failed"; failure: WaniKaniFailure; retryAfterSeconds?: number };

/** What starting one lesson answered. */
export type WaniKaniLessonStartResult =
  | { status: "started" }
  | { status: "dailyLimitReached"; dailyLimit: number; learnedToday: number }
  | { status: "needsToken" }
  | { status: "authRejected" }
  | { status: "failed"; failure: WaniKaniFailure; retryAfterSeconds?: number };

/**
 * Device-local daily goal, and what the account connected to this device has done since local
 * midnight: the lesson starts and the distinct subjects whose reviews WaniKani accepted. Both counts
 * are the account's own — the native side scopes them to the stored credential, which never reaches
 * this layer — and both belong to the date in `activityDate`.
 */
export interface WaniKaniLearningPreferences {
  /** The daily goal the device works to: 1–20, and 15 until the reader sets one. */
  dailyLimit: number;
  /** Unique assignments successfully started today; the number the daily goal is checked against. */
  learnedToday: number;
  /** Unique subjects whose review WaniKani accepted today, or null when the counters could not be read or written. */
  reviewedToday?: number | null;
  /** The local calendar day the counts belong to, `YYYY-MM-DD`. */
  activityDate?: string;
  /**
   * `STORAGE` when today's counters could not be read or written on this device, null otherwise; the
   * hub shows both counts as unavailable while it is set.
   */
  activityFailure?: "STORAGE" | null;
}

/**
 * The review session's own settings. `sessionSize` is 0 for every due subject, or 10–100 in tens; it
 * is kept per connected account on this device.
 */
export interface WaniKaniReviewPreferences {
  sessionSize: number;
}

/** The lesson and audio settings; device-local and never sent to WaniKani. */
export interface WaniKaniLessonPreferences {
  /** 0 is off; otherwise 50–300 in steps of 25: lessons pause while Apprentice items exceed it. */
  apprenticePause: number;
  voice: WaniKaniVoice;
  /** Play a word's recording after a correct reading answer in a review. */
  autoplay: boolean;
}

export type WaniKaniVoice = "female" | "male" | "alternate";

/** A lesson batch left part-way, as the device keeps it: ids and place only, never typed text. */
export interface WaniKaniSavedLesson {
  subjectIds: number[];
  phase: "teaching" | "quizzing";
  teachIndex: number;
  teachStep: number;
  quizIndex: number;
  part: "meaning" | "reading";
  incorrectMeaning: number;
  incorrectReading: number;
  /** The subject at `quizIndex` passed its quiz but its start was not confirmed. */
  startPending: boolean;
  /** The quiz prompts still owed, in order; empty or absent in a record from before the queue. */
  queue?: WaniKaniSavedPrompt[];
  /** The quiz parts already passed. */
  done?: WaniKaniSavedPrompt[];
}

/** One quiz prompt of a saved batch. */
export interface WaniKaniSavedPrompt {
  subjectId: number;
  part: "meaning" | "reading";
}

/** What the lessons row needs from the device alone, with no request. */
export interface WaniKaniLessonOverview {
  /** Unhidden Apprentice (stages 1–4) items in the local assignment copy. */
  apprentice: number;
  /** The pause setting; 0 when off. */
  apprenticeLimit: number;
  paused: boolean;
  /** The account's lesson batch size as last read, or WaniKani's default of 5. */
  batchSize: number;
  saved: WaniKaniSavedLesson | null;
}

/** What resuming an unfinished batch answered: revalidated against the live lesson queue. */
export type WaniKaniLessonResumeResult =
  | {
      status: "ready";
      items: WaniKaniLessonItem[];
      progress: WaniKaniSavedLesson;
      /** Lessons still waiting beyond the resumed batch. */
      remaining: number;
    }
  | { status: "gone" }
  | { status: "needsToken" }
  | { status: "authRejected" }
  | { status: "failed"; failure: WaniKaniFailure; retryAfterSeconds?: number };

/** What asking to play a recording answered. */
export type WaniKaniPlaybackResult =
  | { status: "playing" }
  | { status: "noAudio" }
  | { status: "failed"; failure: WaniKaniFailure };

/** What bringing the copy lookups are marked from up to date answered. */
export interface WaniKaniLookupSyncResult {
  outcome: "UP_TO_DATE" | "SYNCED" | "PARTIAL" | "FAILED" | "AUTH_REJECTED" | "NEEDS_TOKEN";
  /** Subjects the lookup index can resolve now. */
  indexed: number;
  /** Subjects still waiting to be read into it (the pass was capped or cut short). */
  remaining: number;
  syncedAt: number | null;
}
interface GatenWaniKaniNative {
  getLessonPreferences(): Promise<WaniKaniLessonPreferences>;
  setLessonPreferences(
    apprenticePause: number,
    voice: WaniKaniVoice,
    autoplay: boolean
  ): Promise<WaniKaniLessonPreferences>;
  lessonOverview(): Promise<WaniKaniLessonOverview | null>;
  saveLessonProgress(
    subjectIds: number[],
    phase: string,
    teachIndex: number,
    teachStep: number,
    quizIndex: number,
    part: string,
    incorrectMeaning: number,
    incorrectReading: number,
    startPending: boolean,
    queue: WaniKaniSavedPrompt[],
    done: WaniKaniSavedPrompt[]
  ): Promise<boolean>;
  clearLessonProgress(): Promise<boolean>;
  resumeLesson(): Promise<WaniKaniLessonResumeResult>;
  playPronunciation(
    subjectId: number,
    reading: string | null,
    audios: WaniKaniAudio[]
  ): Promise<WaniKaniPlaybackResult>;
  stopPronunciation(): void;
  isConfigured(): Promise<boolean>;
  getLookupProgressEnabled(): Promise<boolean>;
  setLookupProgressEnabled(enabled: boolean): Promise<boolean>;
  lookupProgress(requests: LookupProgressRequest[]): Promise<LookupProgressAnswer>;
  syncLookupProgress(maxAgeMs: number): Promise<WaniKaniLookupSyncResult>;
  getReviewPreferences(): Promise<WaniKaniReviewPreferences>;
  setReviewPreferences(sessionSize: number): Promise<WaniKaniReviewPreferences>;
  getLearningPreferences(): Promise<WaniKaniLearningPreferences>;
  setDailyLessonLimit(limit: number): Promise<WaniKaniLearningPreferences>;
  connect(token: string): Promise<WaniKaniConnectionResult>;
  reconnect(): Promise<WaniKaniConnectionResult>;
  disconnect(): Promise<boolean>;
  lookupKanji(character: string, refresh: boolean): Promise<WaniKaniLookupResult>;
  lookupRadical(id: number, refresh: boolean): Promise<WaniKaniLookupResult>;
  lookupVocabulary(word: string, refresh: boolean): Promise<WaniKaniLookupResult>;
  stats(): Promise<WaniKaniStatsResult>;
  refreshStats(): Promise<WaniKaniStatsResult>;
  reviewQueue(): Promise<WaniKaniReviewQueueResult>;
  lessonsQueue(dailyBudget: number): Promise<WaniKaniLessonQueueResult>;
  readingAnswer(text: string): Promise<string>;
  submitReview(
    subjectId: number,
    incorrectMeaningAnswers: number,
    incorrectReadingAnswers: number
  ): Promise<WaniKaniReviewSubmissionResult>;
  startLesson(assignmentId: number): Promise<WaniKaniLessonStartResult>;
  queueReview(
    assignmentId: number,
    subjectId: number,
    incorrectMeaningAnswers: number,
    incorrectReadingAnswers: number,
    completedAt: number,
    availableAt: number
  ): Promise<WaniKaniQueueReviewResult>;
  drainReviewOutbox(force: boolean): Promise<WaniKaniOutboxDrainResult>;
  reviewOutbox(): Promise<WaniKaniOutboxState>;
  clearRejectedReviews(): Promise<boolean>;
  subjectStatuses(subjectIds: number[]): Promise<{
    syncedAt: number | null;
    statuses: WaniKaniSubjectStatus[];
  }>;
  reviewLedger(): Promise<WaniKaniLedgerSummary>;
}

const GatenWaniKani = NativeModules.GatenWaniKani as GatenWaniKaniNative;

/** Whether lookups are marked with WaniKani progress ("Show WaniKani progress in lookups"); on by default. */
export function getLookupProgressEnabled(): Promise<boolean> {
  return GatenWaniKani.getLookupProgressEnabled();
}

/** Stores the setting and resolves what the device now has. */
export function setLookupProgressEnabled(enabled: boolean): Promise<boolean> {
  return GatenWaniKani.setLookupProgressEnabled(enabled);
}

/**
 * Where kanji and words stand on the account, from the on-device copy alone - no request is made, so
 * it is safe on the lookup path.
 */
export function lookupProgress(requests: LookupProgressRequest[]): Promise<LookupProgressAnswer> {
  return GatenWaniKani.lookupProgress(requests);
}

/**
 * Brings the copy lookups are marked from up to date when it is older than [maxAgeMs]. Called when the
 * app is foregrounded, never from the lookup overlay.
 */
export function syncLookupProgress(maxAgeMs: number): Promise<WaniKaniLookupSyncResult> {
  return GatenWaniKani.syncLookupProgress(maxAgeMs);
}

/** True when a token is stored; cheap enough to call while a screen renders. */
export function isConfigured(): Promise<boolean> {
  return GatenWaniKani.isConfigured();
}

/** Reads the device-local daily goal and successful starts since local midnight. */
export function getLearningPreferences(): Promise<WaniKaniLearningPreferences> {
  return GatenWaniKani.getLearningPreferences();
}

/** Saves a daily goal from 1 through 20; the native side refuses anything outside that range. */
export function setDailyLessonLimit(limit: number): Promise<WaniKaniLearningPreferences> {
  return GatenWaniKani.setDailyLessonLimit(limit);
}

/** Reads the session size setting of the connected account. */
export function getReviewPreferences(): Promise<WaniKaniReviewPreferences> {
  return GatenWaniKani.getReviewPreferences();
}

/** Saves the session size (0 = All, else 10–100 in tens); invalid sizes reject. */
export function setReviewPreferences(sessionSize: number): Promise<WaniKaniReviewPreferences> {
  return GatenWaniKani.setReviewPreferences(sessionSize);
}

/** Checks the token with WaniKani and stores it when it works; a rejected or unreachable token is not stored. */
export function connect(token: string): Promise<WaniKaniConnectionResult> {
  return GatenWaniKani.connect(token);
}

/** Checks the stored token again — the "recheck subscription" action. */
export function reconnect(): Promise<WaniKaniConnectionResult> {
  return GatenWaniKani.reconnect();
}

/** Forgets the token and every cached subject, image and entitlement. */
export function disconnect(): Promise<boolean> {
  return GatenWaniKani.disconnect();
}

/** The content behind a kanji character (one code point, possibly outside the basic plane). */
export function lookupKanji(
  character: string,
  refresh = false
): Promise<WaniKaniLookupResult> {
  return GatenWaniKani.lookupKanji(character, refresh);
}

/** The content behind a radical, by its WaniKani subject id — a kanji component tapped. */
export function lookupRadical(
  id: number,
  refresh = false
): Promise<WaniKaniLookupResult> {
  return GatenWaniKani.lookupRadical(id, refresh);
}

/** The WaniKani vocabulary or kana vocabulary whose characters are [word]. */
export function lookupVocabulary(
  word: string,
  refresh = false
): Promise<WaniKaniLookupResult> {
  return GatenWaniKani.lookupVocabulary(word, refresh);
}

/**
 * The account's own numbers for the dashboard. The token is read on the Kotlin side and never reaches
 * this layer: no argument carries it, and no answer contains it.
 */
export function stats(): Promise<WaniKaniStatsResult> {
  return GatenWaniKani.stats();
}

/** Asks WaniKani again whatever the cache says — the dashboard's refresh action. */
export function refreshStats(): Promise<WaniKaniStatsResult> {
  return GatenWaniKani.refreshStats();
}

/**
 * The subjects WaniKani has available for review right now, in the order they are due. Read fresh
 * every time: a queue is live data, and the copy this answered with is not kept anywhere.
 */
export function reviewQueue(): Promise<WaniKaniReviewQueueResult> {
  return GatenWaniKani.reviewQueue();
}

/**
 * The kana a typed reading spells: romaji converted, katakana folded to hiragana, spacing removed.
 * A text that is not romaji the converter can read in full comes back normalized but unconverted, so
 * comparing it against the item's own readings answers "was this the reading" without any kana
 * handling in the UI.
 */
export function readingAnswer(text: string): Promise<string> {
  return GatenWaniKani.readingAnswer(text);
}

/**
 * Records one completed review for [subjectId], with how many times its meaning and its reading were
 * answered wrongly. Sending it twice would advance the subject twice, so the caller is the one that
 * decides a review is finished — never a timer, and never an animation.
 */
export function submitReview(
  subjectId: number,
  incorrectMeaningAnswers: number,
  incorrectReadingAnswers: number
): Promise<WaniKaniReviewSubmissionResult> {
  return GatenWaniKani.submitReview(
    subjectId,
    incorrectMeaningAnswers,
    incorrectReadingAnswers
  );
}

/**
 * The subjects WaniKani has waiting to be learned right now, in WaniKani's own lesson order. Read
 * fresh every time: a queue is live data, and the copy this answered with is not kept anywhere.
 */
export function lessonsQueue(dailyBudget = Number.MAX_SAFE_INTEGER): Promise<WaniKaniLessonQueueResult> {
  return GatenWaniKani.lessonsQueue(dailyBudget);
}

/** The lesson and audio settings: the Apprentice pause, the voice, and autoplay. */
export function getLessonPreferences(): Promise<WaniKaniLessonPreferences> {
  return GatenWaniKani.getLessonPreferences();
}

export function setLessonPreferences(
  apprenticePause: number,
  voice: WaniKaniVoice,
  autoplay: boolean
): Promise<WaniKaniLessonPreferences> {
  return GatenWaniKani.setLessonPreferences(apprenticePause, voice, autoplay);
}

/** The lessons row's state from the device alone; null when no token is configured. */
export function lessonOverview(): Promise<WaniKaniLessonOverview | null> {
  return GatenWaniKani.lessonOverview();
}

/** Keeps a lesson batch left part-way on the device, so it survives the app being killed. */
export function saveLessonProgress(progress: WaniKaniSavedLesson): Promise<boolean> {
  return GatenWaniKani.saveLessonProgress(
    progress.subjectIds, progress.phase, progress.teachIndex, progress.teachStep,
    progress.quizIndex, progress.part, progress.incorrectMeaning, progress.incorrectReading,
    progress.startPending, progress.queue ?? [], progress.done ?? []
  );
}

export function clearLessonProgress(): Promise<boolean> {
  return GatenWaniKani.clearLessonProgress();
}

/** The unfinished batch revalidated against the live lesson queue. */
export function resumeLesson(): Promise<WaniKaniLessonResumeResult> {
  return GatenWaniKani.resumeLesson();
}

/**
 * Plays a vocabulary word's recording in the reader's voice. `audios` are the candidates the item
 * carried; `reading` is the reading being asked, so a recording of that reading wins.
 */
export function playPronunciation(
  subjectId: number,
  reading: string | null,
  audios: WaniKaniAudio[]
): Promise<WaniKaniPlaybackResult> {
  return GatenWaniKani.playPronunciation(subjectId, reading, audios);
}

export function stopPronunciation(): void {
  GatenWaniKani.stopPronunciation();
}

/**
 * Starts one lesson with `PUT /assignments/<id>/start`, which moves it out of the lessons queue and
 * into reviews. A lesson quiz is never sent as a review, so this is a different call from
 * [submitReview] and takes the assignment id rather than the subject id.
 */
export function startLesson(assignmentId: number): Promise<WaniKaniLessonStartResult> {
  return GatenWaniKani.startLesson(assignmentId);
}

/**
 * Writes a finished review to the on-device outbox and resolves once it is on the disk, so the screen
 * can move on without waiting for the network. One row per assignment: a newer one replaces it.
 * Send with [drainReviewOutbox].
 */
export function queueReview(
  assignmentId: number,
  subjectId: number,
  incorrectMeaningAnswers: number,
  incorrectReadingAnswers: number,
  completedAt: number,
  availableAt: number
): Promise<WaniKaniQueueReviewResult> {
  return GatenWaniKani.queueReview(
    assignmentId, subjectId, incorrectMeaningAnswers, incorrectReadingAnswers, completedAt, availableAt
  );
}

/** Sends the waiting answers; `force` ignores the backoff ("Send again"). */
export function drainReviewOutbox(force = false): Promise<WaniKaniOutboxDrainResult> {
  return GatenWaniKani.drainReviewOutbox(force);
}

/** What the outbox holds: waiting answers, refused ones, and whether to reconnect. */
export function reviewOutbox(): Promise<WaniKaniOutboxState> {
  return GatenWaniKani.reviewOutbox();
}

/** Clears the list of refused reviews once the reader has seen it. */
export function clearRejectedReviews(): Promise<boolean> {
  return GatenWaniKani.clearRejectedReviews();
}

/**
 * Per-subject status from the on-device assignment copy, with no request - for colouring known and
 * learning words. `syncedAt` is null until a review or lesson page has filled the copy.
 */
export function subjectStatuses(
  subjectIds: number[]
): Promise<{ syncedAt: number | null; statuses: WaniKaniSubjectStatus[] }> {
  return GatenWaniKani.subjectStatuses(subjectIds);
}

/** The on-device ledger of accepted reviews, with reviews per local day. */
export function reviewLedger(): Promise<WaniKaniLedgerSummary> {
  return GatenWaniKani.reviewLedger();
}
