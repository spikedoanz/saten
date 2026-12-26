/**
 * The AnkiDroid bridge: the review session and the export settings, delegated to the same Kotlin
 * calls the Compose review screen made.
 *
 * Rejections carry the Kotlin failure's own name as the error code: `ANKI_NOT_INSTALLED`,
 * `ANKI_PERMISSION`, `ANKI_NOT_SET_UP`, `ANKI_NOT_FOUND`, `ANKI_PROVIDER`, `ANKI_MALFORMED`, with
 * the wrapped detail as the message. Export-side failures use `E_ANKI_ADD` / `E_ANKI_REMOVE` / `E_ANKI_EXPORT` with
 * a localised message.
 */
import { NativeModules } from "react-native";
import type {SentenceBox} from "./SatenLookupSheet";

/** Whether review can run on this device. */
export type AnkiStatus = "notInstalled" | "needsPermission" | "ready";

/** One deck of the AnkiDroid collection, with the counts AnkiDroid reports for it. */
export interface AnkiDeckResult {
  id: number;
  name: string;
  newCount: number;
  learnCount: number;
  reviewCount: number;
  filtered: boolean;
}

/**
 * Ratings are held on the device before AnkiDroid is told, each under a growing number. Every answer
 * about them says that those numbered up to `flushedThrough` have left the buffer.
 */
export interface HeldState {
  flushedThrough: number;
}

/** The card a token answers, as the queue described it. */
export interface ServedCard {
  /** The only thing grade() may answer with, spent by the first grade that reaches it. */
  token: number;
  noteId: number;
  ord: number;
  buttonLabels: string[];
  mediaFiles: string[];
  remaining?: number | null;
}

/** What the queue answered: the next card to rate, or none, the newest rating maybe still held. */
export type NextCard = HeldState & (({ kind: "due" } & ServedCard) | { kind: "empty" });

/** One card of the collection as AnkiDroid rendered it. */
export interface AnkiCardResult {
  noteId: number;
  /** AnkiDroid note type ID; used to apply only the mapping configured for this exact model. */
  modelId: number;
  ord: number;
  deckName: string;
  /** AnkiDroid-rendered template HTML: simplified without card CSS where the provider supports it. */
  question: string;
  answer: string;
  /** Note CSS for legacy provider output; empty when question/answer omit card CSS. */
  css: string;
  /** The note type's field names and the note's raw values, in the same order. */
  fieldNames: string[];
  fields: string[];
  typedAnswer: boolean;
}

/** What rating a card did: held under `seq`, or nothing (a stale screen or a second tap). */
export type GradeResult = HeldState & ({ result: "held"; seq: number } | { result: "ignored" });

/** What undo did: the newest held rating discarded and its card armed again, or nothing to undo. */
export type UndoResult = HeldState &
  (({ kind: "undone"; seq: number } & ServedCard) | { kind: "nothing" });

/** What can be done to the card on screen besides rating it. */
export type CardAction = "bury" | "suspend" | "delete";

/** What a card action did: done, or nothing (a stale screen). */
export type CardActionResult = HeldState & { result: "done" | "ignored" };

/** One note a removal would delete. */
export interface RemovableNote {
  noteId: number;
  cardCount: number;
}

/** What removing a word would do: the notes to delete, and the duplicate matches that are kept. */
export interface RemovalPlan {
  notes: RemovableNote[];
  /** The decks those notes' cards are in now; empty if any can't be named. */
  decks: string[];
  /** Matches on the first field that are a different spelling or reading, so are never deleted. */
  keptMatches: number;
}

/** The export settings, the shape getPreferences() answers with and savePreferences() takes. */
export interface AnkiPreferencesResult {
  deckName: string;
  tags: string;
  modelId: number | null;
  modelFields: string[];
  fieldSources: string[];
  front: string;
  back: string;
  css: string;
  cardStyle: AnkiCardStyle;
  imageMode: AnkiImageMode;
  reviewButtons: AnkiReviewButtons;
  /** Why the stored configuration is refused, when it is: DECK, TAGS, FRONT, BACK, CSS or MAPPING. */
  validationError: AnkiSettingsError | null;
}

export type AnkiCardStyle = "WORD" | "SENTENCE";

export type AnkiImageMode = "NONE" | "SPOTLIGHT" | "FULL";

export type AnkiReviewButtons = "FOUR_BUTTONS" | "TWO_BUTTONS";

export type AnkiCardImageMode = "none" | "spotlight" | "full" | "uri";

export interface AnkiCardInput {
  expression: string;
  reading: string;
  meaning: string;
  sentence?: string;
  sentenceFront?: boolean;
  imageMode?: AnkiCardImageMode;
  imageUri?: string;
  sentenceBoxes?: SentenceBox[];
  cropToSentence?: boolean;
}

export interface AnkiImagePreview {
  uri: string | null;
  hasScreenshot: boolean;
}

export type AnkiSettingsError =
  | "DECK"
  | "TAGS"
  | "FRONT"
  | "BACK"
  | "CSS"
  | "MAPPING";

/** What the customise screen can offer from the collection: deck names, and standard note types by id. */
export interface AnkiCollectionResult {
  decks: string[];
  models: Record<string, string>;
}

interface SatenAnkiNative {
  status(): Promise<AnkiStatus>;
  getConfiguredDeckName(): Promise<string>;
  decks(): Promise<AnkiDeckResult[]>;
  counts(queries: string[]): Promise<Array<number | null>>;
  nextCard(deckId: number): Promise<NextCard>;
  card(noteId: number, ord: number): Promise<AnkiCardResult>;
  grade(token: number, ease: number, timeTakenMs: number): Promise<GradeResult>;
  undo(): Promise<UndoResult>;
  cardAction(token: number, action: CardAction): Promise<CardActionResult>;
  flush(): Promise<HeldState>;
  collection(): Promise<AnkiCollectionResult>;
  modelFields(modelId: number): Promise<string[]>;
  addNote(card: AnkiCardInput): Promise<"added" | "duplicate">;
  removalPlan(card: AnkiCardInput): Promise<RemovalPlan>;
  removeNotes(card: AnkiCardInput, noteIds: number[]): Promise<null>;
  generateImagePreview(
    imageMode: AnkiCardImageMode,
    sentenceBoxes: SentenceBox[] | null,
    cropToSentence: boolean
  ): Promise<AnkiImagePreview>;
  hasScreenshot(): Promise<boolean>;
  pickGalleryImage(): Promise<string | null>;
  hasAllCachedMedia(mediaFiles: string[]): Promise<boolean>;
  getPreferences(): Promise<AnkiPreferencesResult>;
  savePreferences(settings: AnkiPreferencesResult): Promise<AnkiSettingsError | null>;
  /** Null means all decks (the default); an empty list means no decks selected. */
  getStudyDeckIds(): Promise<number[] | null>;
  saveStudyDeckIds(ids: number[] | null): Promise<void>;
  shareToAnkiDroid(entry: {
    primary: string;
    kana: string[];
    glosses: string[];
    pos: string[];
  }): Promise<boolean>;
  isDuplicate(card: AnkiCardInput): Promise<boolean>;
  requestPermission(): Promise<boolean>;
  openAnkiDroid(): Promise<boolean>;
}

const SatenAnki = NativeModules.SatenAnki as SatenAnkiNative;

/** Whether review can run here. */
export function status(): Promise<AnkiStatus> {
  return SatenAnki.status();
}

/** The deck "Add to Anki" exports into, the deck picker's default selection. */
export function getConfiguredDeckName(): Promise<string> {
  return SatenAnki.getConfiguredDeckName();
}

/** Every deck AnkiDroid has. */
export function decks(): Promise<AnkiDeckResult[]> {
  return SatenAnki.decks();
}

/**
 * One count per Anki browser search, in order — a read-only count, never a card: the provider is
 * asked for the matching card ids alone, so nothing is fetched, rendered or written. A search this
 * AnkiDroid will not answer (an unknown term on an older provider) comes back as `null` for that
 * entry alone. `rated:`/`prop:rated` count *cards* over AnkiDroid's own study day (the collection's
 * rollover hour, not local midnight), so the same card graded twice in a day counts once.
 */
export function counts(queries: string[]): Promise<Array<number | null>> {
  return SatenAnki.counts(queries);
}

/**
 * The next card to rate in the deck, or nothing due. May send held ratings first; a rejection's
 * `userInfo` then says how many are still `unsent`.
 */
export function nextCard(deckId: number): Promise<NextCard> {
  return SatenAnki.nextCard(deckId);
}

/** One card of the collection as AnkiDroid renders it. */
export function card(noteId: number, ord: number): Promise<AnkiCardResult> {
  return SatenAnki.card(noteId, ord);
}

/**
 * Holds a rating of the card the token was issued for: `ease` (1..the card's own button count), after
 * `timeTakenMs` spent on it. Nothing is sent to AnkiDroid until a flush.
 */
export function grade(
  token: number,
  ease: number,
  timeTakenMs: number
): Promise<GradeResult> {
  return SatenAnki.grade(token, ease, timeTakenMs);
}

/** Discards the newest held rating. */
export function undo(): Promise<UndoResult> {
  return SatenAnki.undo();
}

/**
 * Buries, suspends or deletes the card the token was issued for. AnkiDroid is told at once, so undo
 * does not cover it. Deleting removes the card's whole note.
 */
export function cardAction(token: number, action: CardAction): Promise<CardActionResult> {
  return SatenAnki.cardAction(token, action);
}

/** Sends every held rating, oldest first; a rejection leaves the unsent ones held. */
export function flush(): Promise<HeldState> {
  return SatenAnki.flush();
}

/** Every deck name and standard note type the collection offers. */
export function collection(): Promise<AnkiCollectionResult> {
  return SatenAnki.collection();
}

/** The field names of the standard note type, in Anki's order. */
export function modelFields(modelId: number): Promise<string[]> {
  return SatenAnki.modelFields(modelId);
}

/** Adds one note into the configured deck; `duplicate` when the note is already there. */
export function addNote(card: AnkiCardInput): Promise<"added" | "duplicate"> {
  return SatenAnki.addNote(card);
}

/** What removing [card] would delete, read before the reader confirms it. Writes nothing. */
export function removalPlan(card: AnkiCardInput): Promise<RemovalPlan> {
  return SatenAnki.removalPlan(card);
}

/** Deletes the confirmed notes of [card], with their cards and review history. */
export function removeNotes(
  card: AnkiCardInput,
  noteIds: number[]
): Promise<null> {
  return SatenAnki.removeNotes(card, noteIds);
}

/** The saved export settings, with their validation verdict. */
export function getPreferences(): Promise<AnkiPreferencesResult> {
  return SatenAnki.getPreferences();
}

/**
 * Hands one entry to AnkiDroid's own add screen — the fallback when the database permission is
 * not granted, since the reader picks the deck and the note type there. Resolves `false` when
 * nothing on the device can take the share.
 */
export function shareToAnkiDroid(entry: {
  primary: string;
  kana: string[];
  glosses: string[];
  pos: string[];
}): Promise<boolean> {
  return SatenAnki.shareToAnkiDroid(entry);
}

/**
 * Whether [card] is already in the deck an add would write to, judged against the saved
 * settings. A provider failure, a broken configuration or a vanished note type reads as `false`
 * — never an error.
 */
export function isDuplicate(card: AnkiCardInput): Promise<boolean> {
  return SatenAnki.isDuplicate(card);
}

/**
 * Asks the reader for AnkiDroid's database permission. Resolves `true` when they granted it;
 * nothing is exported on a grant — exporting stays the button's next tap.
 */
export function requestPermission(): Promise<boolean> {
  return SatenAnki.requestPermission();
}

/** Opens AnkiDroid itself; false when it is not visible or launches nothing, never an error. */
export function openAnkiDroid(): Promise<boolean> {
  return SatenAnki.openAnkiDroid();
}

/**
 * Saves the settings (the native side normalises the deck name and the tags) and answers with the
 * validation verdict on what was stored — an invalid configuration is saved as it is, not replaced.
 */
export function savePreferences(
  settings: AnkiPreferencesResult
): Promise<AnkiSettingsError | null> {
  return SatenAnki.savePreferences(settings);
}

/** The selected review decks; null means all decks for existing installs. */
export function getStudyDeckIds(): Promise<number[] | null> {
  return SatenAnki.getStudyDeckIds();
}

/** Saves selected review deck ids independently of the export destination. */
export function saveStudyDeckIds(ids: number[] | null): Promise<void> {
  return SatenAnki.saveStudyDeckIds(ids);
}

export function generateImagePreview(
  imageMode: AnkiCardImageMode,
  sentenceBoxes: SentenceBox[] | null = null,
  cropToSentence: boolean = true
): Promise<AnkiImagePreview> {
  return SatenAnki.generateImagePreview(imageMode, sentenceBoxes, cropToSentence);
}

export function hasScreenshot(): Promise<boolean> {
  return SatenAnki.hasScreenshot();
}

export function pickGalleryImage(): Promise<string | null> {
  return SatenAnki.pickGalleryImage();
}

export function hasAllCachedMedia(mediaFiles: string[]): Promise<boolean> {
  return SatenAnki.hasAllCachedMedia(mediaFiles);
}
