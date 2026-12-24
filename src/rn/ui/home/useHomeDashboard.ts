/**
 * Gaten
 * Copyright (C) 2026 Anurag Raut
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

/** The home screen's read-only view of Anki, WaniKani and locally opened dictionary entries. */
import {useCallback, useEffect, useRef, useState} from "react";
import {AppState} from "react-native";
import * as Anki from "../../native/GatenAnki";
import * as GatenDict from "../../native/GatenDict";
import type {AnkiDeckResult} from "../../native/GatenAnki";
import type {FrequentLookup} from "../../native/GatenDict";
import type {WaniKaniFailure} from "../../native/GatenWaniKani";
import {loadAnkiDecks, useAnkiDecks, type AnkiDecksState} from "../anki/useAnkiDecks";
import {useWaniKaniStats} from "../analytics/useWaniKaniStats";
import {primeRecentLookupHits} from "../search/searchStore";
import {
  addToAnki,
  buildAnkiCard,
  exportStateFor,
  undoAdd,
  type ExportOutcome,
  type ExportState,
} from "../search/useAnkiExport";
import {
  FREQUENT_CANDIDATES,
  FREQUENT_SHOWN,
  HIDDEN_SNACKBAR_MS,
  leavesAfterAdd,
  newcomerFrequentIds,
  reconcileFrequentReload,
  restoreFrequent,
  selectFrequent,
  withoutFrequent,
  type FrequentRowEnter,
} from "../search/frequentLookups";
import {useWaniKaniLedger} from "../analytics/useWaniKaniLedger";
import {STUDY_DAYS, resolveHomeStreak, type HomeStreakState} from "./streak";

export type {HomeStreakState, HomeWeekday} from "./streak";

export type FrequentNotice =
  | {kind: "removed"; row: FrequentLookup; index: number}
  | {
      kind: "added";
      row: FrequentLookup;
      index: number;
      outcome: ExportOutcome;
      since: number;
    }
  | {kind: "undoFailed"; row: FrequentLookup; message: string};

export type HomeAnkiStatus =
  | "loading"
  | "connected"
  | "missing"
  | "permissionNeeded"
  | "notSetUp"
  | "error";

export interface HomeAnkiState {
  status: HomeAnkiStatus;
  deckName: string | null;
  newCount: number | null;
  learnCount: number | null;
  reviewCount: number | null;
  dueCount: number | null;
  /** Distinct cards reviewed today across the whole Anki collection. */
  completedToday: number | null;
  error: string | null;
  refreshing: boolean;
}

export type HomeWaniKaniStatus =
  | "loading"
  | "connected"
  | "disconnected"
  | "authRejected"
  | "error";

export interface HomeWaniKaniState {
  status: HomeWaniKaniStatus;
  /** Reviews WaniKani says are available in the current hour. */
  dueNow: number | null;
  /** Sum of WaniKani's actual hourly forecast buckets covering the next 24 hours. */
  dueNext24Hours: number | null;
  /** WaniKani's existing stats response has no completed-review history. */
  completedToday: null;
  error: string | null;
  /** The named reason the last read failed, so the card can tell "no internet" from a retry. */
  failure: WaniKaniFailure | null;
  refreshing: boolean;
}

export type FrequentLookupsStatus = "loading" | "ready" | "error";

export interface HomeDashboardData {
  anki: HomeAnkiState;
  waniKani: HomeWaniKaniState;
  streak: HomeStreakState;
  /** Up to five words looked up at least twice in 30 days, without the ones already in Anki. */
  frequentLookups: FrequentLookup[];
  frequentLookupsStatus: FrequentLookupsStatus;
  frequentLookupsError: string | null;
  /** AnkiDroid answered when the list was read, so its words were filtered and can be added. */
  frequentAnkiReady: boolean;
  refreshAnki: () => void;
  refreshWaniKani: () => void;
  refreshFrequentLookups: () => void;
  frequentNotice: FrequentNotice | null;
  frequentRowEnter: (entryId: number) => FrequentRowEnter;
  frequentRollbackVersion: (entryId: number) => number;
  hideFrequent: (row: FrequentLookup) => void;
  beginAddFrequent: (row: FrequentLookup) => void;
  completeAddFrequentLeave: (row: FrequentLookup) => void;
  undoFrequentNotice: () => void;
  dismissFrequentNotice: () => void;
}

/** How many study days Home's week and its streak are drawn from, today first. */

const NO_ENTER: FrequentRowEnter = {kind: "none"};

interface PendingAddSession {
  row: FrequentLookup;
  index: number;
  before: ExportState["kind"];
  since: number;
  leaveDone: boolean;
  removedFromList: boolean;
  addDone: boolean;
  addSucceeded: boolean;
  outcome: ExportOutcome | null;
}

const EMPTY_ANKI: HomeAnkiState = {
  status: "loading",
  deckName: null,
  newCount: null,
  learnCount: null,
  reviewCount: null,
  dueCount: null,
  completedToday: null,
  error: null,
  refreshing: false,
};

const EMPTY_STREAK: HomeStreakState = {
  status: "loading",
  days: null,
  atLeastSevenDays: false,
  capped: false,
  weekdays: [],
  completedToday: null,
  error: null,
  includesAnki: false,
  includesWaniKani: false,
};

const EMPTY_WANIKANI: HomeWaniKaniState = {
  status: "loading",
  dueNow: null,
  dueNext24Hours: null,
  completedToday: null,
  error: null,
  failure: null,
  refreshing: false,
};

function errorCode(error: unknown): string {
  if (typeof error === "object" && error != null && "code" in error && typeof error.code === "string") {
    return error.code.replace(/^ANKI_/, "");
  }
  return "PROVIDER";
}

function errorMessage(error: unknown): string {
  if (error instanceof Error && error.message) return error.message;
  const code = errorCode(error);
  return code === "PROVIDER" ? String(error) : code;
}

/** The seven study-day searches Home's week and its streak need, today first. */
function studyDayQueries(): string[] {
  return Array.from({length: STUDY_DAYS}, (_, daysAgo) => `prop:rated=${daysAgo === 0 ? 0 : -daysAgo}`);
}

/**
 * Reads the collection-wide study days behind Home's week. This is Home's own read rather than the
 * shared deck list's: the picker has no use for a week of history, so it does not pay for one.
 */
async function readStudyDays(): Promise<Array<number | null>> {
  const counts = await Anki.counts(studyDayQueries());
  return Array.from({length: STUDY_DAYS}, (_, index) => counts[index] ?? null);
}

/** The due counts of the decks the reader studies; a parent's counts already include its children. */
function studyTotals(decks: AnkiDeckResult[] | null): {newCount: number; learnCount: number; reviewCount: number} {
  if (decks == null) return {newCount: 0, learnCount: 0, reviewCount: 0};
  return decks
    .filter((deck) => !decks.some((parent) => deck.name.startsWith(`${parent.name}::`)))
    .reduce(
      (sum, deck) => ({
        newCount: sum.newCount + deck.newCount,
        learnCount: sum.learnCount + deck.learnCount,
        reviewCount: sum.reviewCount + deck.reviewCount,
      }),
      {newCount: 0, learnCount: 0, reviewCount: 0},
    );
}

/**
 * Home's Anki card, as the shared deck list has it. The card never invents a number the list does not
 * hold: a service that is missing or unpermitted says so, a refresh that failed keeps the last counts
 * with the failure beside them, and the list's own status carries the loading state.
 */
function ankiCard(decks: AnkiDecksState, completedToday: number | null): HomeAnkiState {
  if (decks.status === "idle" || decks.status === "loading") {
    return {...EMPTY_ANKI, refreshing: true};
  }
  if (decks.status === "unavailable") {
    const status: HomeAnkiStatus =
      decks.failure === "NOT_INSTALLED" ? "missing" :
      decks.failure === "PERMISSION" ? "permissionNeeded" :
      decks.failure === "NOT_SET_UP" ? "notSetUp" : "error";
    return {...EMPTY_ANKI, status, error: status === "error" ? "Anki could not be read" : null};
  }
  const totals = studyTotals(decks.studyDecks);
  return {
    status: decks.failure == null ? "connected" : "error",
    deckName: null,
    ...totals,
    dueCount: totals.newCount + totals.learnCount + totals.reviewCount,
    completedToday,
    error: decks.failure == null ? null : "Refresh failed",
    refreshing: decks.refreshing,
  };
}

/**
 * Loads home data once when the screen mounts — every tab is mounted up front, so the numbers are
 * already there when the reader swipes to Home — and refreshes again when the app returns to the
 * foreground or Home comes back to the front of its own stack. Independent reads keep a history
 * failure from masking either study service.
 *
 * [focused] is Home's own visibility, as the screen's `useIsFocused` reports it. The words looked
 * up often follow it: a word opened from Home's search or from the lookup overlay is recorded while Home sits
 * behind that page, so the list is read again as soon as Home is back in front. The study services
 * are only read on a mount or a foreground return, which is what keeps a tab switch from asking
 * AnkiDroid anything.
 */
export function useHomeDashboard(focused: boolean): HomeDashboardData {
  const waniKaniStats = useWaniKaniStats();
  const decks = useAnkiDecks();
  const [daily, setDaily] = useState<Array<number | null> | null>(null);
  const [dailyError, setDailyError] = useState<string | null>(null);
  const [frequentLookups, setFrequentLookups] = useState<FrequentLookup[]>([]);
  const [frequentLookupsStatus, setFrequentLookupsStatus] = useState<FrequentLookupsStatus>("loading");
  const [frequentLookupsError, setFrequentLookupsError] = useState<string | null>(null);
  const [frequentAnkiReady, setFrequentAnkiReady] = useState(false);
  const [frequentNotice, setFrequentNotice] = useState<FrequentNotice | null>(null);
  const [rollbackVersions, setRollbackVersions] = useState<Record<number, number>>({});
  const frequentLookupsRef = useRef<FrequentLookup[]>(frequentLookups);
  frequentLookupsRef.current = frequentLookups;
  const frequentLookupsStatusRef = useRef<FrequentLookupsStatus>(frequentLookupsStatus);
  frequentLookupsStatusRef.current = frequentLookupsStatus;
  const pendingHiddenRef = useRef<Map<number, number>>(new Map());
  const pendingRestoredRef = useRef<Map<number, {row: FrequentLookup; index: number}>>(new Map());
  const pendingAddsRef = useRef<Map<number, PendingAddSession>>(new Map());
  const enterIntentsRef = useRef<Map<number, FrequentRowEnter>>(new Map());
  const hiding = useRef<Promise<void>>(Promise.resolve());
  const focusedRef = useRef(focused);
  focusedRef.current = focused;
  const daysGeneration = useRef(0);
  const historyGeneration = useRef(0);

  useEffect(() => {
    for (const row of frequentLookups) {
      enterIntentsRef.current.delete(row.entry.id);
    }
  }, [frequentLookups]);

  const addPendingHidden = useCallback((entryId: number) => {
    pendingHiddenRef.current.set(entryId, (pendingHiddenRef.current.get(entryId) ?? 0) + 1);
  }, []);

  const removePendingHidden = useCallback((entryId: number) => {
    const count = (pendingHiddenRef.current.get(entryId) ?? 0) - 1;
    if (count <= 0) pendingHiddenRef.current.delete(entryId);
    else pendingHiddenRef.current.set(entryId, count);
  }, []);

  const clearPendingHidden = useCallback((entryId: number) => {
    pendingHiddenRef.current.delete(entryId);
  }, []);

  const loadStudyDays = useCallback(() => {
    const mine = daysGeneration.current + 1;
    daysGeneration.current = mine;
    setDailyError(null);
    void readStudyDays()
      .then((counts) => {
        if (mine !== daysGeneration.current) return;
        setDaily(counts);
      })
      .catch((error: unknown) => {
        if (mine !== daysGeneration.current) return;
        setDailyError(errorMessage(error));
      });
  }, []);

  const loadFrequentLookups = useCallback((options?: {animateNewcomers?: boolean}) => {
    const mine = historyGeneration.current + 1;
    historyGeneration.current = mine;
    setFrequentLookupsStatus((current) => (current === "ready" ? "ready" : "loading"));
    setFrequentLookupsError(null);
    void (async () => {
      const candidates = await GatenDict.frequentLookups(FREQUENT_CANDIDATES);
      const ankiReady = await Anki.status().then((status) => status === "ready", () => false);
      const kept = await selectFrequent(
        candidates,
        ankiReady ? (row) => Anki.isDuplicate(buildAnkiCard(row.entry)) : null,
      );
      return {kept, ankiReady};
    })()
      .then(({kept, ankiReady}) => {
        if (mine !== historyGeneration.current) return;
        const excludedIds = new Set(pendingHiddenRef.current.keys());
        const restored = Array.from(pendingRestoredRef.current.values());
        const next = reconcileFrequentReload(kept, excludedIds, restored, FREQUENT_SHOWN);
        primeRecentLookupHits(next.map((row) => row.entry));
        if (options?.animateNewcomers && frequentLookupsStatusRef.current === "ready") {
          for (const entryId of newcomerFrequentIds(frequentLookupsRef.current, next)) {
            if (!enterIntentsRef.current.has(entryId)) {
              enterIntentsRef.current.set(entryId, {kind: "newcomer"});
            }
          }
        }
        setFrequentLookups(next);
        setFrequentAnkiReady(ankiReady);
        setFrequentLookupsStatus("ready");
        setFrequentLookupsError(null);
      })
      .catch((error: unknown) => {
        if (mine !== historyGeneration.current) return;
        setFrequentLookupsStatus("error");
        setFrequentLookupsError(errorMessage(error));
      });
  }, []);

  const refreshFrequentLookups = useCallback(() => {
    loadFrequentLookups();
  }, [loadFrequentLookups]);

  /**
   * The two reads a mount, a foreground return and the Anki card's own retry all want: the shared
   * deck list and Home's week of study days. The words looked up often are deliberately not in here — they
   * follow Home's own visibility below, which a foreground return does not change.
   */
  const loadServices = useCallback(() => {
    void loadAnkiDecks();
    loadStudyDays();
  }, [loadStudyDays]);

  useEffect(() => {
    loadServices();
  }, [loadServices]);

  useEffect(() => {
    const subscription = AppState.addEventListener("change", (status) => {
      if (status !== "active") return;
      loadServices();
      loadFrequentLookups();
    });
    return () => subscription.remove();
  }, [loadServices, loadFrequentLookups]);

  // Nothing tells Home that the lookup history grew — the word was opened from a page pushed over it
  // — so the list is read again every time Home is back in front, not only at startup. A tab switch
  // counts: the reader may have looked a word up from the lookup mode's own overlay while away. The
  // study reads above are left out of this; the only AnkiDroid queries a tab switch makes are the
  // few duplicate checks that keep words already in Anki off the list.
  useEffect(() => {
    if (focused) {
      loadFrequentLookups();
    }
  }, [focused, loadFrequentLookups]);

  const persistHide = useCallback(
    (entryId: number, alreadyExcluded: boolean) => {
      if (!alreadyExcluded) {
        addPendingHidden(entryId);
        setFrequentLookups((rows) => withoutFrequent(rows, entryId));
      }
      const saved = hiding.current
        .catch(() => {})
        .then(() => GatenDict.hideFromFrequent(entryId));
      hiding.current = saved;
      saved.then(
        () => {
          removePendingHidden(entryId);
          loadFrequentLookups({animateNewcomers: true});
        },
        (error: unknown) => {
          console.warn("Could not hide the word from the frequent list", error);
          removePendingHidden(entryId);
          setFrequentNotice((current) =>
            current != null && current.kind !== "undoFailed" && current.row.entry.id === entryId ? null : current,
          );
          loadFrequentLookups();
        },
      );
    },
    [addPendingHidden, loadFrequentLookups, removePendingHidden],
  );

  const finalizeAddSession = useCallback(
    (session: PendingAddSession) => {
      const entryId = session.row.entry.id;
      if (pendingAddsRef.current.get(entryId) !== session) return;
      pendingAddsRef.current.delete(entryId);
      if (session.addSucceeded && session.outcome != null) {
        persistHide(entryId, session.removedFromList);
        if (focusedRef.current) {
          setFrequentNotice({
            kind: "added",
            row: session.row,
            index: session.index,
            outcome: session.outcome,
            since: session.since,
          });
        }
        return;
      }
      if (session.removedFromList) {
        removePendingHidden(entryId);
        enterIntentsRef.current.set(entryId, {kind: "rollback"});
        setFrequentLookups((rows) => restoreFrequent(rows, session.row, session.index, FREQUENT_SHOWN));
      } else {
        setRollbackVersions((prev) => ({...prev, [entryId]: (prev[entryId] ?? 0) + 1}));
      }
    },
    [persistHide, removePendingHidden],
  );

  const hideFrequent = useCallback(
    (row: FrequentLookup) => {
      const entryId = row.entry.id;
      const index = Math.max(
        0,
        frequentLookupsRef.current.findIndex((item) => item.entry.id === entryId),
      );
      pendingRestoredRef.current.delete(entryId);
      persistHide(entryId, false);
      setFrequentNotice({kind: "removed", row, index});
    },
    [persistHide],
  );

  const beginAddFrequent = useCallback(
    (row: FrequentLookup) => {
      const entryId = row.entry.id;
      if (pendingAddsRef.current.has(entryId)) return;
      const index = Math.max(
        0,
        frequentLookupsRef.current.findIndex((item) => item.entry.id === entryId),
      );
      const session: PendingAddSession = {
        row,
        index,
        before: exportStateFor(entryId).kind,
        since: Date.now(),
        leaveDone: false,
        removedFromList: false,
        addDone: false,
        addSucceeded: false,
        outcome: null,
      };
      pendingAddsRef.current.set(entryId, session);
      pendingRestoredRef.current.delete(entryId);
      void addToAnki(row.entry).then(() => {
        if (pendingAddsRef.current.get(entryId) !== session) return;
        const after = exportStateFor(entryId);
        session.addDone = true;
        if (after.kind === "done" && leavesAfterAdd(session.before, after.kind)) {
          session.addSucceeded = true;
          session.outcome = after.outcome;
        }
        if (session.leaveDone) {
          finalizeAddSession(session);
        }
      });
    },
    [finalizeAddSession],
  );

  const completeAddFrequentLeave = useCallback(
    (row: FrequentLookup) => {
      const entryId = row.entry.id;
      const session = pendingAddsRef.current.get(entryId);
      if (!session || session.leaveDone) return;
      session.leaveDone = true;
      if (session.addDone) {
        finalizeAddSession(session);
        return;
      }
      session.removedFromList = true;
      addPendingHidden(entryId);
      setFrequentLookups((rows) => withoutFrequent(rows, entryId));
    },
    [addPendingHidden, finalizeAddSession],
  );

  const undoFrequentNotice = useCallback(() => {
    const notice = frequentNotice;
    setFrequentNotice(null);
    if (notice == null || notice.kind === "undoFailed") return;
    const {row, index} = notice;
    const entryId = row.entry.id;
    if (notice.kind === "removed") {
      clearPendingHidden(entryId);
      enterIntentsRef.current.set(entryId, {kind: "undo", direction: -1});
      pendingRestoredRef.current.set(entryId, {row, index});
      setFrequentLookups((rows) => restoreFrequent(rows, row, index, FREQUENT_SHOWN));
      const undone = hiding.current
        .catch(() => {})
        .then(() => GatenDict.unhideFromFrequent(entryId));
      hiding.current = undone;
      undone.then(
        () => {
          pendingRestoredRef.current.delete(entryId);
          loadFrequentLookups();
        },
        (error: unknown) => {
          console.warn("Could not show the hidden word again", error);
          pendingRestoredRef.current.delete(entryId);
          loadFrequentLookups();
        },
      );
      return;
    }
    const undone = hiding.current
      .catch(() => {})
      .then(async () => {
        let failed = false;
        if (notice.outcome === "added") {
          const result = await undoAdd(row.entry, notice.since);
          if (result.error != null) {
            failed = true;
            if (focusedRef.current) {
              setFrequentNotice({kind: "undoFailed", row, message: result.error});
            }
          }
        }
        await GatenDict.unhideFromFrequent(entryId);
        if (!failed) {
          clearPendingHidden(entryId);
          enterIntentsRef.current.set(entryId, {kind: "undo", direction: 1});
        }
      });
    hiding.current = undone;
    undone.then(
      () => loadFrequentLookups(),
      (error: unknown) => {
        console.warn("Could not show the hidden word again", error);
        loadFrequentLookups();
      },
    );
  }, [clearPendingHidden, frequentNotice, loadFrequentLookups]);

  const frequentRowEnter = useCallback(
    (entryId: number): FrequentRowEnter => enterIntentsRef.current.get(entryId) ?? NO_ENTER,
    [],
  );

  const frequentRollbackVersion = useCallback(
    (entryId: number): number => rollbackVersions[entryId] ?? 0,
    [rollbackVersions],
  );

  const dismissFrequentNotice = useCallback(() => setFrequentNotice(null), []);

  // Undo is offered for a few seconds, then what the snackbar reported simply stands.
  useEffect(() => {
    if (frequentNotice == null) return;
    const timer = setTimeout(() => setFrequentNotice(null), HIDDEN_SNACKBAR_MS);
    return () => clearTimeout(timer);
  }, [frequentNotice]);

  // Leaving Home ends the offer: the snackbar belongs to the list the reader was looking at.
  useEffect(() => {
    if (!focused) setFrequentNotice(null);
  }, [focused]);

  const waniKaniConnected = waniKaniStats.status === "ready" || waniKaniStats.status === "refreshing";
  const ledger = useWaniKaniLedger(waniKaniConnected, focused);
  const anki = ankiCard(decks, daily?.[0] ?? null);
  const ankiUnavailable =
    decks.status === "unavailable" &&
    (decks.failure === "NOT_INSTALLED" || decks.failure === "PERMISSION" || decks.failure === "NOT_SET_UP");
  const streak = resolveHomeStreak({
    ankiUnavailable,
    daily,
    dailyError,
    waniKaniConnected,
    waniKaniLoading: waniKaniStats.status === "loading",
    ledger,
  });

  let waniKani: HomeWaniKaniState;
  switch (waniKaniStats.status) {
    case "ready":
    case "refreshing": {
      const snapshot = waniKaniStats.snapshot;
      waniKani = {
        status: "connected",
        dueNow: snapshot?.dueNow ?? null,
        dueNext24Hours:
          snapshot?.forecast.reduce((total, bucket) => total + bucket.count, 0) ?? null,
        completedToday: null,
        error: waniKaniStats.message ?? waniKaniStats.failure,
        failure: waniKaniStats.failure,
        refreshing: waniKaniStats.status === "refreshing",
      };
      break;
    }
    case "needsToken":
      waniKani = {...EMPTY_WANIKANI, status: "disconnected"};
      break;
    case "authRejected":
      waniKani = {...EMPTY_WANIKANI, status: "authRejected"};
      break;
    case "failed":
      waniKani = {
        ...EMPTY_WANIKANI,
        status: "error",
        error: waniKaniStats.message ?? waniKaniStats.failure,
        failure: waniKaniStats.failure,
      };
      break;
    default:
      waniKani = EMPTY_WANIKANI;
  }

  return {
    anki,
    waniKani,
    streak,
    frequentLookups,
    frequentLookupsStatus,
    frequentLookupsError,
    frequentAnkiReady,
    refreshAnki: loadServices,
    refreshWaniKani: waniKaniStats.refresh,
    refreshFrequentLookups,
    frequentNotice,
    frequentRowEnter,
    frequentRollbackVersion,
    hideFrequent,
    beginAddFrequent,
    completeAddFrequentLeave,
    undoFrequentNotice,
    dismissFrequentNotice,
  };
}
