/**
 * Gaten
 * Copyright (C) 2026 Anurag Raut
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

/**
 * Home's week and its daily streak, as pure arithmetic: no React and no bridge, so the rule — which
 * day counts as studied — can be tested without a phone.
 *
 * A day counts as studied when Anki OR the WaniKani ledger has activity on it. The ledger is what
 * Gaten itself sent to WaniKani, so it can say "reviewed" but never "did not review" for a day before
 * its first entry: those days are unknown to it, and an unknown WaniKani day never turns a day that
 * Anki answered into anything but what Anki said. With no ledger — WaniKani not connected, or never
 * read — every day is Anki's alone and the result is the Anki-only streak it always was.
 */
import {ledgerActivity} from "../analytics/model";
import type {WaniKaniLedgerSummary} from "../../native/GatenWaniKani";

/** How many study days Home's week and its streak are drawn from, today first. */
export const STUDY_DAYS = 7;

export interface HomeWeekday {
  key: string;
  /** Local calendar weekday for this position in the week. */
  label: string;
  daysAgo: number;
  active: boolean | null;
  completed: number | null;
  today: boolean;
}

export interface HomeStreakState {
  status: "loading" | "ready" | "unavailable";
  /** Current consecutive study days, capped to the observed seven-day window. */
  days: number | null;
  /** True when all seven observed days are active, so the actual streak may be longer. */
  atLeastSevenDays: boolean;
  /** True when the streak reaches the oldest observed day, so older activity could extend it. */
  capped: boolean;
  /** Monday through Sunday for the local week; future days are null. */
  weekdays: HomeWeekday[];
  /** Cards reviewed today in Anki plus reviews Gaten sent to WaniKani today. */
  completedToday: number | null;
  error: string | null;
  /** True when Anki's study-day counts were part of this streak. */
  includesAnki: boolean;
  /** True when WaniKani's ledger was part of this streak. */
  includesWaniKani: boolean;
}

export interface HomeStreakInput {
  /** True when AnkiDroid is missing, unpermitted, not set up, or failed to answer. */
  ankiUnavailable: boolean;
  /** The seven study-day counts read from AnkiDroid, or null when unread/unavailable. */
  daily: Array<number | null> | null;
  /** Error message if reading AnkiDroid's study days failed. */
  dailyError: string | null;
  /** True when WaniKani is connected (ready or refreshing). */
  waniKaniConnected: boolean;
  /** True while WaniKani's connection status is still being checked. */
  waniKaniLoading: boolean;
  /** The local WaniKani review ledger, or null if disconnected or still loading. */
  ledger: WaniKaniLedgerSummary | null;
  now?: number;
}

/**
 * One day's activity from the two sources. Anki's count and the ledger's are summed when either shows
 * activity; a zero needs Anki's own answer (the ledger's zero is only "none sent through Gaten"); and
 * a day neither source can speak for stays null.
 */
export function combineDay(anki: number | null, wanikani: number | null): number | null {
  const total = (anki ?? 0) + (wanikani ?? 0);
  if (total > 0) return total;
  return anki;
}

function weekday(date: Date): string {
  return ["Sun", "Mon", "Tue", "Wed", "Thu", "Fri", "Sat"][date.getDay()];
}

function localDateKey(date: Date): string {
  const year = date.getFullYear();
  const month = String(date.getMonth() + 1).padStart(2, "0");
  const day = String(date.getDate()).padStart(2, "0");
  return `${year}-${month}-${day}`;
}

function buildWeekdays(daily: Array<number | null>, now: number): HomeWeekday[] {
  const today = new Date(now);
  const todayDate = new Date(today.getFullYear(), today.getMonth(), today.getDate());
  const daysSinceMonday = (todayDate.getDay() + 6) % 7;
  const monday = new Date(todayDate);
  monday.setDate(monday.getDate() - daysSinceMonday);
  return Array.from({length: 7}, (_, index): HomeWeekday => {
    const date = new Date(monday);
    date.setDate(monday.getDate() + index);
    const daysAgo = Math.round((todayDate.getTime() - date.getTime()) / 86_400_000);
    const completed = daysAgo < 0 ? null : daily[daysAgo] ?? null;
    return {
      key: localDateKey(date),
      label: weekday(date),
      daysAgo,
      active: completed == null ? null : completed > 0,
      completed,
      today: daysAgo === 0,
    };
  });
}

/**
 * Turns Anki's current-to-older study-day counts, and the WaniKani ledger when there is one, into the
 * current calendar week and a bounded streak. When Anki is absent (`null`), computes a WaniKani-only
 * streak from the ledger if connected, or returns `unavailable` when neither source exists.
 */
export function makeStreak(
  anki: Array<number | null> | null,
  ledger: WaniKaniLedgerSummary | null = null,
  now: number = Date.now()
): HomeStreakState {
  const wanikani = ledger == null ? null : ledgerActivity(ledger, now, STUDY_DAYS).activity;
  const includesAnki = anki != null;
  const includesWaniKani = ledger != null;

  if (anki == null) {
    if (wanikani == null) {
      return {
        status: "unavailable",
        days: null,
        atLeastSevenDays: false,
        capped: false,
        weekdays: buildWeekdays([], now),
        completedToday: null,
        error: "Connect Anki or WaniKani to track study days",
        includesAnki: false,
        includesWaniKani: false,
      };
    }
    const daily = Array.from({length: STUDY_DAYS}, (_, daysAgo) => wanikani[daysAgo]?.cards ?? null);
    const todayCount = daily[0] ?? null;
    const weekdays = buildWeekdays(daily, now);
    // A WaniKani-only streak starts on today if studied today, or continues from yesterday while
    // today has no reviews yet. Days before the first ledger entry are null (unknown) and stop it.
    let index = (todayCount ?? 0) > 0 ? 0 : 1;
    let days = 0;
    while (index < daily.length && (daily[index] ?? 0) > 0) {
      days += 1;
      index += 1;
    }
    const capped = days > 0 && index === daily.length;
    return {
      status: "ready",
      days,
      atLeastSevenDays: days >= 7,
      capped,
      weekdays,
      completedToday: todayCount,
      error: null,
      includesAnki: false,
      includesWaniKani: true,
    };
  }

  const daily = anki.map((count, daysAgo) => combineDay(count, wanikani?.[daysAgo]?.cards ?? null));
  const todayCount = daily[0] ?? null;
  const weekdays = buildWeekdays(daily, now);
  const completeWeek = daily.filter((count): count is number => count != null);
  if (daily.length !== STUDY_DAYS || completeWeek.length !== STUDY_DAYS) {
    return {
      status: "unavailable",
      days: null,
      atLeastSevenDays: false,
      capped: false,
      weekdays,
      completedToday: todayCount,
      error: "Anki could not answer all seven study-day counts",
      includesAnki: true,
      includesWaniKani,
    };
  }

  // A streak remains active during today's study day until it ends, even before the first review.
  let index = completeWeek[0] > 0 ? 0 : 1;
  let days = 0;
  while (index < completeWeek.length && completeWeek[index] > 0) {
    days += 1;
    index += 1;
  }
  const capped = days > 0 && index === completeWeek.length;
  return {
    status: "ready",
    days,
    atLeastSevenDays: days >= 7,
    capped,
    weekdays,
    completedToday: todayCount,
    error: null,
    includesAnki: true,
    includesWaniKani,
  };
}

/**
 * Resolves Home's daily streak from whichever study sources are available: Anki-only, WaniKani-only,
 * the union of both, loading while waiting on an unread source, or unavailable when neither exists.
 */
export function resolveHomeStreak(input: HomeStreakInput): HomeStreakState {
  const now = input.now ?? Date.now();
  const ledger = input.waniKaniConnected ? input.ledger : null;

  if (!input.ankiUnavailable && input.daily != null) {
    const week = makeStreak(input.daily, ledger, now);
    return input.dailyError == null ? week : {...week, error: input.dailyError};
  }

  if (input.ankiUnavailable || input.dailyError != null) {
    if (input.waniKaniConnected) {
      if (ledger == null) {
        return {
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
      }
      return makeStreak(null, ledger, now);
    }
    if (input.waniKaniLoading) {
      return {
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
    }
    const unavailable = makeStreak(null, null, now);
    return {...unavailable, error: input.dailyError ?? unavailable.error};
  }

  return {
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
}

/** Honest-state accessibility description naming which sources contribute to the streak. */
export function streakBannerLabel(streak: Pick<HomeStreakState, "status" | "includesAnki" | "includesWaniKani">): string {
  if (streak.includesAnki && streak.includesWaniKani) {
    return "Daily streak. A day counts when Anki or the WaniKani reviews Gaten sent show activity. Anki study days follow your collection's rollover.";
  }
  if (streak.includesWaniKani) {
    return "Daily streak. A day counts when the WaniKani reviews Gaten sent show activity.";
  }
  if (streak.includesAnki) {
    return "Daily streak. Anki study days follow your collection's rollover.";
  }
  if (streak.status === "loading") {
    return "Daily streak.";
  }
  return "Daily streak. Connect Anki or WaniKani to track study days.";
}

/** Source prefix for a weekday accessibility label so only the active source(s) are named. */
export function streakWeekdaySourcePrefix(
  streak: Pick<HomeStreakState, "includesAnki" | "includesWaniKani">
): string {
  if (streak.includesAnki && streak.includesWaniKani) return "";
  if (streak.includesWaniKani) return "WaniKani ";
  if (streak.includesAnki) return "Anki ";
  return "";
}
