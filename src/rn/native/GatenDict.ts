/**
 * The dictionary bridge: the search screen's rows, straight from [DictionarySearch].
 *
 * Everything is resolved on the Kotlin side — ranking, kana folding, deinflection, romaji — the
 * JS side only renders. Rejections: `E_DICT_OPEN` when the database could not be opened.
 */
import { NativeModules } from "react-native";

/** How one result reached the query, most likely first: exact, then folded/deinflected, then the romaji reader's collapsed reading, then a prefix suggestion. */
export type SearchMatch = "EXACT" | "NORMALIZED" | "LOOSE" | "PREFIX" | "ENGLISH";

/** One row of the search screen: the entry, how it matched, and the form of it that matched. */
export interface SearchResult {
  /** The JMdict id, or a negative stable id for a JMnedict proper noun. */
  id: number;
  /** The display form: the first kanji form when there is one, otherwise the first kana form. */
  primary: string;
  headword?: string;
  kanji: string[];
  kana: string[];
  /** The first senses' English glosses. */
  glosses: string[];
  /** Human-readable parts of speech. */
  pos: string[];
  common: boolean;
  match: SearchMatch;
  form: string;
  matchedSense?: number;
}

/** One example sentence from the bundled corpus: the Japanese line and its English translation. */
export interface SentenceExample {
  japanese: string;
  english: string;
}

export interface FuriganaSpan {
  start: number;
  end: number;
  reading: string;
}

/** Where a counted lookup came from: the lookup sheet, or a word opened from a search result. */
export type LookupSource = "sheet" | "search";

/** A word the reader looked up more than once lately: its entry, how often, and when last. */
export interface FrequentLookup {
  entry: SearchResult;
  /** Lookups in the last 30 days; two within half an hour count once. */
  count: number;
  /** The latest of them, epoch milliseconds. */
  lastAt: number;
}

interface GatenDictNative {
  search(query: string): Promise<SearchResult[]>;
  examples(term: string): Promise<SentenceExample[]>;
  furigana?(sentence: string): Promise<FuriganaSpan[]>;
  isSearchable(query: string): Promise<boolean>;
  recentLookups(): Promise<SearchResult[]>;
  rememberLookup(entry: SearchResult): Promise<void>;
  recentSearches(): Promise<string[]>;
  rememberSearch(query: string): Promise<void>;
  recordLookup(entry: SearchResult, source: LookupSource): Promise<void>;
  frequentLookups(limit: number): Promise<FrequentLookup[]>;
  hideFromFrequent(entryId: number): Promise<void>;
  unhideFromFrequent(entryId: number): Promise<void>;
  lookupCount(entryId: number): Promise<number>;
}

export function displayHeadword(hit: Pick<SearchResult, "primary" | "headword">): string {
  return hit.headword || hit.primary;
}

const GatenDict = NativeModules.GatenDict as GatenDictNative;

/** The results for `query`, most likely first. A query the dictionary cannot answer is an empty list, not an error. */
export function search(query: string): Promise<SearchResult[]> {
  return GatenDict.search(query);
}

/**
 * Up to three example sentences containing `term`, shortest first, read from the bundled Tanaka
 * Corpus. This never touches the network; an empty list means the corpus has no sentence for the
 * word.
 */
export function lookupExamples(term: string): Promise<SentenceExample[]> {
  return GatenDict.examples(term);
}

export function lookupFurigana(sentence: string): Promise<FuriganaSpan[]> {
  if (typeof GatenDict?.furigana !== "function") {
    return Promise.resolve([]);
  }
  return GatenDict.furigana(sentence);
}

/** True when `query` is something the dictionary can be asked about: Japanese, or full romaji. */
export function isSearchable(query: string): Promise<boolean> {
  return GatenDict.isSearchable(query);
}

/** The twelve most recently opened word entries, kept on this device. */
export function recentLookups(): Promise<SearchResult[]> {
  return GatenDict.recentLookups();
}

const recentLookupListeners = new Set<() => void>();

/** Calls `listener` each time the recent lookups change; returns the way to stop listening. */
export function onRecentLookupsChanged(listener: () => void): () => void {
  recentLookupListeners.add(listener);
  return () => {
    recentLookupListeners.delete(listener);
  };
}

/** Records an entry when its word-detail page opens, then tells whoever is showing the list. */
export function rememberLookup(entry: SearchResult): Promise<void> {
  return GatenDict.rememberLookup(entry).then(() => {
    recentLookupListeners.forEach((listener) => listener());
  });
}

/** The six queries searched with most recently, newest first, kept on this device. */
export function recentSearches(): Promise<string[]> {
  return GatenDict.recentSearches();
}

/** Records a query the reader searched with. */
export function rememberSearch(query: string): Promise<void> {
  return GatenDict.rememberSearch(query);
}

/** Counts one lookup of `entry` towards how often the reader looks the word up. */
export function recordLookup(entry: SearchResult, source: LookupSource): Promise<void> {
  return GatenDict.recordLookup(entry, source);
}

/** Words looked up at least twice in the last 30 days, most often first, then most recent. */
export function frequentLookups(limit: number): Promise<FrequentLookup[]> {
  return GatenDict.frequentLookups(limit);
}

/** Hides the word from Home's "Looked up often" for good; its lookups are still counted. */
export function hideFromFrequent(entryId: number): Promise<void> {
  return GatenDict.hideFromFrequent(entryId);
}

/** Shows a hidden word in "Looked up often" again: the undo of `hideFromFrequent`. */
export function unhideFromFrequent(entryId: number): Promise<void> {
  return GatenDict.unhideFromFrequent(entryId);
}

/** How many times the word was looked up in the last 30 days. */
export function lookupCount(entryId: number): Promise<number> {
  return GatenDict.lookupCount(entryId);
}
