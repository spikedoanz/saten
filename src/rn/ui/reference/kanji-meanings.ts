import { capitaliseGloss } from "../search/meaningList";

export type KanjiMeaningSource = "wanikani" | "rtk";

export interface KanjiMeaningResolution {
  meaning: string | null;
  cacheable: boolean;
}

export interface WaniKaniKanjiLookupShape {
  status: string;
  subject?: {
    kind: string;
    primaryMeaning: string;
  };
}

export interface RtkKanjiLookupShape {
  status: string;
  entry?: {
    keyword: string;
  };
}

export function kanjiMeaningCacheKey(source: KanjiMeaningSource, character: string): string {
  return `${source}:${character}`;
}

export function extractWaniKaniKanjiMeaning(
  result: WaniKaniKanjiLookupShape,
): KanjiMeaningResolution {
  if (result.status === "available" && result.subject?.kind === "kanji") {
    const meaning = result.subject.primaryMeaning.trim();
    return { meaning: meaning.length > 0 ? meaning : null, cacheable: true };
  }
  if (result.status === "noEntry" || result.status === "restricted") {
    return { meaning: null, cacheable: true };
  }
  return { meaning: null, cacheable: false };
}

export function extractRtkKanjiMeaning(
  result: RtkKanjiLookupShape,
): KanjiMeaningResolution {
  if (result.status === "available" && result.entry != null) {
    const keyword = result.entry.keyword.trim();
    return { meaning: keyword.length > 0 ? capitaliseGloss(keyword) : null, cacheable: true };
  }
  if (result.status === "notAvailable") {
    return { meaning: null, cacheable: true };
  }
  return { meaning: null, cacheable: false };
}

export function missingMeaningCharacters(
  characters: readonly string[],
  source: KanjiMeaningSource,
  cache: ReadonlyMap<string, string | null>,
): string[] {
  const seen = new Set<string>();
  const missing: string[] = [];
  for (const character of characters) {
    if (character.length === 0 || seen.has(character)) continue;
    seen.add(character);
    if (!cache.has(kanjiMeaningCacheKey(source, character))) {
      missing.push(character);
    }
  }
  return missing;
}

export function selectCachedKanjiMeanings(
  characters: readonly string[],
  source: KanjiMeaningSource,
  cache: ReadonlyMap<string, string | null>,
): Map<string, string> {
  const out = new Map<string, string>();
  for (const character of characters) {
    const meaning = cache.get(kanjiMeaningCacheKey(source, character));
    if (meaning != null && meaning.length > 0) {
      out.set(character, meaning);
    }
  }
  return out;
}

export function kanjiPillAccessibilityLabel(
  character: string,
  meaning: string | null | undefined,
): string {
  return meaning != null && meaning.length > 0
    ? `${character}, ${meaning}, open kanji details`
    : `${character}, open kanji details`;
}
