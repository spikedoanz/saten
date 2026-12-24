import {useEffect, useMemo, useState} from "react";
import * as GatenWaniKani from "../../native/GatenWaniKani";
import {subscribeLookupProgressChanged} from "./lookupProgressEvents";
import {
  requestKey,
  type LookupProgressAnswer,
  type LookupProgressItem,
  type LookupProgressRequest,
} from "./lookupProgressModel";

const NOTHING: ReadonlyMap<string, LookupProgressItem> = new Map();

export interface LookupProgressState {
  enabled: boolean;
  syncedAt: number | null;
  /** Keyed by {@link requestKey}; empty until the device answers, and when it is off. */
  items: ReadonlyMap<string, LookupProgressItem>;
}

const EMPTY: LookupProgressState = {enabled: false, syncedAt: null, items: NOTHING};

/**
 * Where [requests] stand on the connected account, read from the device's local copy. It never waits
 * on the network and never blocks the screen: the first frame has no marks, and they appear when the
 * (local) answer arrives. A failed read leaves them off.
 */
export function useLookupProgress(requests: LookupProgressRequest[]): LookupProgressState {
  const key = useMemo(() => requests.map(requestKey).join("\n"), [requests]);
  const [state, setState] = useState<LookupProgressState>(EMPTY);
  const [revision, setRevision] = useState(0);

  useEffect(() => {
    return subscribeLookupProgressChanged(() => {
      setRevision((current) => current + 1);
    });
  }, []);

  useEffect(() => {
    let cancelled = false;
    if (key.length === 0) {
      setState(EMPTY);
      return;
    }
    const wanted = key.split("\n").map((entry): LookupProgressRequest => {
      const split = entry.indexOf(":");
      return {kind: entry.slice(0, split) === "kanji" ? "kanji" : "word", text: entry.slice(split + 1)};
    });
    GatenWaniKani.lookupProgress(wanted)
      .then((answer: LookupProgressAnswer) => {
        if (cancelled) return;
        const items = new Map<string, LookupProgressItem>();
        if (answer.enabled) {
          for (const item of answer.items) items.set(requestKey(item), item);
        }
        setState({enabled: answer.enabled, syncedAt: answer.syncedAt, items});
      })
      .catch(() => {
        if (!cancelled) setState(EMPTY);
      });
    return () => {
      cancelled = true;
    };
  }, [key, revision]);

  return state;
}
