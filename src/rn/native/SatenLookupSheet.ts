/**
 * The lookup-sheet bridge: the RN sheet inside the native accessibility overlay.
 *
 * The overlay owns the window, the frozen capture, OCR and selection; the sheet inside it is this
 * app's own React Native UI, mounted by the overlay onto the application's React host. Native
 * publishes the whole state on every change (including the resolved entries, so the sheet never
 * re-searches), and JS calls the methods here to act on the session. Nothing touches the Activity.
 */
import {DeviceEventEmitter, NativeModules} from "react-native";
import type {SearchResult} from "./SatenDict";

/** Which surface the sheet is showing. `hidden` keeps the surface mounted while the panel exits. */
export type LookupSheetMode = "sheet" | "search" | "empty" | "hidden";

export interface SentenceBox {
  left: number;
  top: number;
  right: number;
  bottom: number;
}

/** One resolved scanned word and the dictionary entries the overlay found for it. */
export interface LookupSheetWord {
  surface: string;
  baseForm: string;
  context: string;
  start: number;
  end: number;
  sentenceBoxes: SentenceBox[];
  entries: SearchResult[];
}

/** One complete sheet state, rebuilt by native on every change. */
export interface LookupSheetState {
  /** The lookup session this state belongs to; the mount ignores states from other sessions. */
  sessionId: string;
  mode: LookupSheetMode;
  source: string;
  words: LookupSheetWord[];
  selected: number;
  /**
   * The index of the word the reader's finger landed on, or -1 when the gesture named no single
   * word (a lasso, or a tap between words). Only this word counts as looked up on its own.
   */
  touched: number;
  query: string;
  emptyKind: "noText" | "noMatches" | null;
  cropToSentence: boolean;
}

interface SatenLookupSheetNative {
  close(): void;
  selectAgain(): void;
  textEntryActive(active: boolean): void;
  ready(): void;
  openSettingsPage(page: string): void;
  getState(): Promise<Record<string, unknown>>;
}

const SatenLookupSheet = NativeModules.SatenLookupSheet as SatenLookupSheetNative;

/** The JS event carrying one raw state map. */
export const LOOKUP_SHEET_STATE_EVENT = "saten.lookupSheetState";

/** Parses one raw native map into the typed state; a malformed map is an empty sheet, never a crash. */
export function parseState(raw: Record<string, unknown>): LookupSheetState {
  // No mode at all is the pre-first-publish mount: stay out of the way until native says what to
  // draw, so a surface that mounts a frame early never flashes an empty shell.
  const mode =
    raw.mode === "search" || raw.mode === "empty" || raw.mode === "hidden"
      ? raw.mode
      : raw.mode === "sheet"
        ? "sheet"
        : "hidden";
  let words: LookupSheetWord[] = [];
  if (typeof raw.words === "string" && raw.words.length > 0) {
    try {
      words = JSON.parse(raw.words) as LookupSheetWord[];
    } catch {
      words = [];
    }
  }
  const emptyKind =
    raw.emptyKind === "noText" || raw.emptyKind === "noMatches" ? raw.emptyKind : null;
  return {
    sessionId: typeof raw.sessionId === "string" ? raw.sessionId : "",
    mode,
    source: typeof raw.source === "string" ? raw.source : "",
    words,
    selected: typeof raw.selected === "number" ? raw.selected : 0,
    touched: typeof raw.touched === "number" ? raw.touched : -1,
    query: typeof raw.query === "string" ? raw.query : "",
    emptyKind,
    cropToSentence: typeof raw.cropToSentence === "boolean" ? raw.cropToSentence : true,
  };
}

/** Close the lookup and dismiss the overlay. */
export function close(): void {
  SatenLookupSheet.close();
}

/** Discard the current result and return to selection. */
export function selectAgain(): void {
  SatenLookupSheet.selectAgain();
}

/** Tell the overlay whether the sheet's own field is editing, for focus-loss attribution. */
export function setTextEntryActive(active: boolean): void {
  SatenLookupSheet.textEntryActive(active);
}

/** Tell the overlay the sheet has drawn its first frame. */
export function ready(): void {
  SatenLookupSheet.ready();
}

/** Open the app's WaniKani settings page from the sheet's kanji panel. */
export function openSettingsPage(page: string): void {
  SatenLookupSheet.openSettingsPage(page);
}

/** The current state, so a mount that missed an event still renders the right thing. */
export function getState(): Promise<Record<string, unknown>> {
  return SatenLookupSheet.getState();
}

/** One new raw state from native. */
export function addLookupSheetStateListener(
  listener: (state: Record<string, unknown>) => void,
): {remove: () => void} {
  return DeviceEventEmitter.addListener(LOOKUP_SHEET_STATE_EVENT, listener);
}
