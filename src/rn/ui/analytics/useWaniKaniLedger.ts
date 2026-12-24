/**
 * Gaten
 * Copyright (C) 2026 Anurag Raut
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

/**
 * The on-device ledger of reviews Gaten sent to WaniKani, as Home's streak and Analytics' study
 * activity read it. The read is one local file, never a request, so it is taken whenever the reader
 * comes to a screen that shows it (and back to the app) rather than cached for minutes: a review
 * finished a moment ago is already in it. A read that fails leaves the last answer alone — a ledger
 * that could not be read is not an empty one.
 */
import {useEffect, useState} from "react";
import {AppState} from "react-native";
import * as GatenWaniKani from "../../native/GatenWaniKani";
import type {WaniKaniLedgerSummary} from "../../native/GatenWaniKani";

/**
 * The ledger while WaniKani is [connected], read again each time the screen comes to the [focused]
 * front. Null before the first read and whenever WaniKani is not connected, so a disconnected account
 * shows nothing of it; a screen that merely loses focus keeps what it had.
 */
export function useWaniKaniLedger(connected: boolean, focused: boolean): WaniKaniLedgerSummary | null {
  const [ledger, setLedger] = useState<WaniKaniLedgerSummary | null>(null);

  useEffect(() => {
    if (!connected) {
      setLedger(null);
      return;
    }
    if (!focused) {
      return;
    }
    let cancelled = false;
    const read = () => {
      GatenWaniKani.reviewLedger().then(
        (answer) => {
          if (!cancelled) setLedger(answer);
        },
        () => {
          // Keep what was read before.
        }
      );
    };
    read();
    const subscription = AppState.addEventListener("change", (status) => {
      if (status === "active") read();
    });
    return () => {
      cancelled = true;
      subscription.remove();
    };
  }, [connected, focused]);

  return ledger;
}
