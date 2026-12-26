/**
 * Saten
 * Copyright (C) 2026 Anurag Raut
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

/**
 * The AnkiDroid deck list, held outside any component because two surfaces read it: Home's Anki card
 * and the review flow's deck picker. Reading it separately in each is how the two could disagree —
 * the card kept the count a finished session had already worked off — and how one deck list could be
 * read twice within a moment.
 *
 * The hub also reads one collection-wide study-day count. That search settles independently of the
 * decks, so unavailable analytics cannot prevent the reader from starting a session. The seven
 * study days behind Home's week and its streak remain Home's own read.
 *
 * The shape follows the app's other stores: one state object, subscribers, a read that a second
 * caller joins rather than repeats, and the numbers already on screen kept while a refresh is in
 * flight. A read that fails keeps the last list and reports the failure beside it; only a service
 * that has gone away entirely — AnkiDroid uninstalled, its database permission taken back — takes the
 * list with it, because then those decks are no longer ours to show.
 */
import {useCallback, useEffect, useSyncExternalStore} from "react";
import * as Anki from "../../native/SatenAnki";
import type {AnkiDeckResult} from "../../native/SatenAnki";

/** Why the decks are not on screen, in the names the rest of the Anki code uses. */
export type AnkiDecksFailure = "NOT_INSTALLED" | "PERMISSION" | "NOT_SET_UP" | "PROVIDER";

/** What Home's Anki card and the deck picker both draw from. */
export interface AnkiDecksState {
  /**
   * "idle" before anything is read, "loading" while the first read is on its way, "ready" while
   * there is a list to show — possibly with a [failure] beside it — and "unavailable" when a read
   * failed and there is no list to show.
   */
  status: "idle" | "loading" | "ready" | "unavailable";
  /** Why the list is missing or stale. Null when the last read was answered. */
  failure: AnkiDecksFailure | null;
  /** Every deck AnkiDroid lists, or null before the first read settles. */
  decks: AnkiDeckResult[] | null;
  /** The decks the reader studies, in the same order, or null before the first read settles. */
  studyDecks: AnkiDeckResult[] | null;
  /** The deck Saten exports to, so the picker opens on the deck the reader already chose. */
  configuredDeckName: string;
  /** True while a read is in flight; whatever is already on screen stays up. */
  refreshing: boolean;
  /** Distinct cards studied across all decks in AnkiDroid's current study day. */
  studiedToday: number | null;
  todayRefreshing: boolean;
  /** An independent failure: the deck list can still be ready when this search is unavailable. */
  todayFailure: AnkiDecksFailure | null;
}

let state: AnkiDecksState = {
  status: "idle",
  failure: null,
  decks: null,
  studyDecks: null,
  configuredDeckName: "",
  refreshing: false,
  studiedToday: null,
  todayRefreshing: false,
  todayFailure: null,
};

const listeners = new Set<() => void>();

let inFlight: Promise<void> | null = null;
let decksGeneration = 0;
let todayInFlight: Promise<void> | null = null;
let todayGeneration = 0;

function set(patch: Partial<AnkiDecksState>) {
  state = {...state, ...patch};
  for (const listener of listeners) {
    listener();
  }
}

function subscribe(listener: () => void): () => void {
  listeners.add(listener);
  return () => {
    listeners.delete(listener);
  };
}

function failureOf(error: unknown): AnkiDecksFailure {
  const code =
    typeof error === "object" && error != null && "code" in error && typeof error.code === "string"
      ? error.code
      : "";
  const named = /^ANKI_([A-Z_]+)$/.exec(code)?.[1];
  if (named === "NOT_INSTALLED" || named === "PERMISSION" || named === "NOT_SET_UP") {
    return named;
  }
  return "PROVIDER";
}

/** The deck list as it stands, for anything that is not a component. */
export function getAnkiDecks(): AnkiDecksState {
  return state;
}

function loadToday(force = false): void {
  if (!force && todayInFlight != null) return;
  todayGeneration += 1;
  const generation = todayGeneration;
  set({todayRefreshing: true});
  const tracked = (async () => {
    try {
      const counts = await Anki.counts(["prop:rated=0"]);
      if (generation !== todayGeneration) return;
      const value = counts[0];
      if (value == null || !Number.isSafeInteger(value) || value < 0) {
        set({todayFailure: "PROVIDER"});
      } else {
        set({studiedToday: value, todayFailure: null});
      }
    } catch (error) {
      if (generation !== todayGeneration) return;
      set({todayFailure: failureOf(error)});
    } finally {
      if (generation === todayGeneration) set({todayRefreshing: false});
    }
  })().finally(() => {
    if (todayInFlight === tracked) todayInFlight = null;
  });
  todayInFlight = tracked;
}

export function loadAnkiDecks(force = false): Promise<void> {
  if (!force && inFlight) {
    return inFlight;
  }
  decksGeneration += 1;
  const generation = decksGeneration;
  set({
    status: state.decks == null ? "loading" : state.status,
    refreshing: true,
  });
  const tracked = (async () => {
    try {
      const status = await Anki.status();
      if (generation !== decksGeneration) return;
      if (status !== "ready") {
        throw {code: status === "notInstalled" ? "ANKI_NOT_INSTALLED" : "ANKI_PERMISSION"};
      }
      loadToday(force);
      const [decks, configuredDeckName, includedIds] = await Promise.all([
        Anki.decks(),
        Anki.getConfiguredDeckName().catch(() => ""),
        Anki.getStudyDeckIds(),
      ]);
      if (generation !== decksGeneration) return;
      set({
        status: "ready",
        failure: null,
        decks,
        studyDecks: includedIds == null ? decks : decks.filter((deck) => includedIds.includes(deck.id)),
        configuredDeckName,
        refreshing: false,
      });
    } catch (error) {
      if (generation !== decksGeneration) return;
      const failure = failureOf(error);
      const gone = failure === "NOT_INSTALLED" || failure === "PERMISSION";
      if (gone) {
        todayGeneration += 1;
        todayInFlight = null;
      }
      set({
        status: gone || state.decks == null ? "unavailable" : "ready",
        failure,
        decks: gone ? null : state.decks,
        studyDecks: gone ? null : state.studyDecks,
        refreshing: false,
        ...(gone ? {studiedToday: null, todayRefreshing: false, todayFailure: failure} : {}),
      });
    }
  })().finally(() => {
    if (inFlight === tracked) {
      inFlight = null;
    }
  });
  inFlight = tracked;
  return tracked;
}

/**
 * The deck list as it stands, for a surface that reports it but must not start a read of its own —
 * the setup help shows what the screen behind it already read, and the screen's own resume is what
 * keeps it current.
 */
export function useAnkiDecksState(): AnkiDecksState {
  return useSyncExternalStore(subscribe, getAnkiDecks);
}

/**
 * The deck list both surfaces read. The read happens when the screen mounts — Home is mounted up
 * front, so the card has its numbers before the reader arrives — and a foreground return is left to
 * the caller that already listens for one, so no render and no tab switch asks AnkiDroid anything.
 */
export function useAnkiDecks(): AnkiDecksState & {refresh: () => void} {
  const current = useAnkiDecksState();
  const refresh = useCallback(() => {
    void loadAnkiDecks();
  }, []);
  useEffect(() => {
    void loadAnkiDecks();
  }, []);
  return {...current, refresh};
}
