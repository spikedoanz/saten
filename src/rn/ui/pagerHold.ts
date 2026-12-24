/**
 * Gaten
 * Copyright (C) 2026 Anurag Raut
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

import {useSyncExternalStore} from "react";

/**
 * Holds the tab pager still while a swipe on the page owns the finger. The pager is a native Compose
 * pager that starts dragging after the platform touch slop — sooner than a row's own pan can take a
 * sideways drag — so a row swipe on Home would otherwise also move the pager to Analytics. A row
 * holds the pager from touch-down to release; `SwipeGate` turns the pager's swipe off while any hold
 * is in place.
 */
let holds = 0;
const listeners = new Set<() => void>();

function emit() {
  listeners.forEach((listener) => listener());
}

/** Takes a hold; returns the release, which only ever releases once. */
export function holdPager(): () => void {
  holds += 1;
  if (holds === 1) emit();
  let released = false;
  return () => {
    if (released) return;
    released = true;
    holds -= 1;
    if (holds === 0) emit();
  };
}

function subscribe(listener: () => void) {
  listeners.add(listener);
  return () => {
    listeners.delete(listener);
  };
}

function snapshot() {
  return holds > 0;
}

/** Whether any swipe on the page is holding the pager still. */
export function usePagerHeld(): boolean {
  return useSyncExternalStore(subscribe, snapshot, snapshot);
}
