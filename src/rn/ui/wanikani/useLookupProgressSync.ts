import {useEffect} from "react";
import {AppState} from "react-native";
import * as GatenWaniKani from "../../native/GatenWaniKani";
import {notifyLookupProgressChanged} from "./lookupProgressEvents";

/** A copy synced more recently than this is not synced again on automatic triggers. */
export const FOREGROUND_SYNC_MAX_AGE_MS = 15 * 60 * 1000;

export interface LookupProgressSyncDeps {
  isConfigured: () => Promise<boolean>;
  getLookupProgressEnabled: () => Promise<boolean>;
  syncLookupProgress: (maxAgeMs: number) => Promise<unknown>;
  notifyChanged?: () => void;
  maxAgeMs?: number;
}

/**
 * Builds a single-flight, toggle-checked sync trigger around [deps]. Never throws: offline,
 * rate-limited, or rejected runs keep the local copy intact and let the next trigger try again.
 */
export function createLookupProgressSyncer(deps: LookupProgressSyncDeps): () => Promise<boolean> {
  let inFlight: Promise<boolean> | null = null;
  const maxAgeMs = deps.maxAgeMs ?? FOREGROUND_SYNC_MAX_AGE_MS;

  return () => {
    if (inFlight != null) return inFlight;
    const run = (async (): Promise<boolean> => {
      try {
        if (!(await deps.isConfigured())) return false;
        if (!(await deps.getLookupProgressEnabled())) return false;
        await deps.syncLookupProgress(maxAgeMs);
        deps.notifyChanged?.();
        return true;
      } catch {
        // Offline, rate limited, or rejected: the copy that is there keeps answering.
        return false;
      } finally {
        inFlight = null;
      }
    })();
    inFlight = run;
    return run;
  };
}

const syncLookupProgressOnce = createLookupProgressSyncer({
  isConfigured: GatenWaniKani.isConfigured,
  getLookupProgressEnabled: GatenWaniKani.getLookupProgressEnabled,
  syncLookupProgress: GatenWaniKani.syncLookupProgress,
  notifyChanged: notifyLookupProgressChanged,
});

/**
 * Triggers a background delta sync of the lookup-progress copy when WaniKani is connected and the
 * "Show WaniKani progress in lookups" setting is enabled, respecting [FOREGROUND_SYNC_MAX_AGE_MS]
 * and the shared single-flight lock. Never called from the accessibility overlay.
 */
export function triggerLookupProgressSync(): Promise<boolean> {
  return syncLookupProgressOnce();
}

/**
 * Keeps the copy that lookups are marked from fresh: once at start and each time the app comes to the
 * foreground, with a token connected and the setting on, it asks the device for a delta sync (skipped
 * while the copy is under [FOREGROUND_SYNC_MAX_AGE_MS] old). It runs in the app, in the background of
 * whatever the reader is doing; the lookup overlay never calls it, so a lookup pays nothing for it.
 */
export function useLookupProgressSync(): void {
  useEffect(() => {
    void triggerLookupProgressSync();
    const subscription = AppState.addEventListener("change", (state) => {
      if (state === "active") void triggerLookupProgressSync();
    });
    return () => subscription.remove();
  }, []);
}
