import { useEffect, useMemo, useState } from "react";
import * as GatenRtk from "../../native/GatenRtk";
import * as GatenWaniKani from "../../native/GatenWaniKani";
import {
  extractRtkKanjiMeaning,
  extractWaniKaniKanjiMeaning,
  kanjiMeaningCacheKey,
  missingMeaningCharacters,
  selectCachedKanjiMeanings,
  type KanjiMeaningResolution,
  type KanjiMeaningSource,
} from "./kanji-meanings";

const resolvedCache = new Map<string, string | null>();
const inFlight = new Map<string, Promise<KanjiMeaningResolution>>();

function resolveOne(
  source: KanjiMeaningSource,
  character: string,
): Promise<KanjiMeaningResolution> {
  const key = kanjiMeaningCacheKey(source, character);
  if (resolvedCache.has(key)) {
    return Promise.resolve({ meaning: resolvedCache.get(key) ?? null, cacheable: true });
  }
  const existing = inFlight.get(key);
  if (existing != null) {
    return existing;
  }
  const request = (
    source === "rtk"
      ? GatenRtk.lookupKanji(character).then(extractRtkKanjiMeaning)
      : GatenWaniKani.lookupKanji(character, false).then(extractWaniKaniKanjiMeaning)
  )
    .then((resolution) => {
      if (resolution.cacheable) {
        resolvedCache.set(key, resolution.meaning);
      }
      return resolution;
    })
    .catch((): KanjiMeaningResolution => ({ meaning: null, cacheable: false }))
    .finally(() => {
      inFlight.delete(key);
    });
  inFlight.set(key, request);
  return request;
}

export function useKanjiMeanings(
  characters: readonly string[],
  source: KanjiMeaningSource,
): ReadonlyMap<string, string> {
  const charsKey = characters.join("\n");
  const stableCharacters = useMemo(
    () => (charsKey === "" ? [] : charsKey.split("\n")),
    [charsKey],
  );
  const [meanings, setMeanings] = useState<Map<string, string>>(() =>
    selectCachedKanjiMeanings(stableCharacters, source, resolvedCache),
  );

  useEffect(() => {
    setMeanings(selectCachedKanjiMeanings(stableCharacters, source, resolvedCache));

    const missing = missingMeaningCharacters(stableCharacters, source, resolvedCache);
    if (missing.length === 0) {
      return;
    }

    let cancelled = false;
    void Promise.all(missing.map((character) => resolveOne(source, character))).then(() => {
      if (cancelled) return;
      setMeanings(selectCachedKanjiMeanings(stableCharacters, source, resolvedCache));
    });

    return () => {
      cancelled = true;
    };
  }, [source, stableCharacters]);

  return meanings;
}
