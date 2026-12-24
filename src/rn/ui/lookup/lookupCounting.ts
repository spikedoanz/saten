/**
 * Gaten
 * Copyright (C) 2026 Anurag Raut
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

/**
 * Which word the lookup sheet counts as looked up, kept free of React and of the native modules so
 * it runs under node's test runner.
 *
 * A tap reads the whole line and the sheet shows every word in it as a tab, but the reader opened
 * only one of them. So a word counts — in the 30-day tally and in the recent list — only when it is
 * the word the finger landed on, a tab the reader picked, the only word the gesture found, or a
 * word picked from the sheet's search results. Every other word in the line is just present.
 */

/** Where the counted lookup came from; mirrors `LookupSource` in the native bridge. */
export type SheetLookupSource = "sheet" | "search";

/** What the sheet is showing, as far as counting is concerned. */
export interface SheetShowing {
  /** How a searched entry was reached, or null when the sheet shows one of the scanned words. */
  searchedOrigin: "search" | "recent" | null;
  /** True when the reader picked the selected tab themselves. */
  picked: boolean;
  /** The index of the shown word in the scanned words. */
  selected: number;
  /** The index of the word the finger landed on, or -1 when the gesture named no single word. */
  touched: number;
  /** How many words the gesture found. */
  wordCount: number;
}

/** What to do with the shown word: whether to tally it (and from where) and whether to keep it in recents. */
export interface SheetCounting {
  tally: SheetLookupSource | null;
  remember: boolean;
}

export function sheetCounting(showing: SheetShowing): SheetCounting {
  if (showing.searchedOrigin === "search") return {tally: "search", remember: true};
  // A word reopened from the recent list moves back to the top of it but is not looked up again.
  if (showing.searchedOrigin === "recent") return {tally: null, remember: true};
  const opened =
    showing.picked ||
    (showing.touched >= 0 && showing.touched === showing.selected) ||
    showing.wordCount === 1;
  return opened ? {tally: "sheet", remember: true} : {tally: null, remember: false};
}
