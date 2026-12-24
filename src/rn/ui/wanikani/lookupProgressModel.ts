/**
 * Where a kanji or a word stands on the connected WaniKani account, as the lookup sheet and the word
 * page mark it. Pure: no imports, so the rules load in the Node tests.
 *
 * The groups are the Analytics SRS spread's (Apprentice 1-4, Guru 5-6, Master 7, Enlightened 8,
 * Burned 9). The mark is a row of five pips: the number of pips filled says the group, each filled pip
 * is the reader's accent at the Analytics ladder's strength (20/40/60/80/100 %), and a lesson that is
 * waiting is five empty pips. A locked subject, and one WaniKani does not have for this account, draw
 * nothing - an unknown is never shown as a low stage. The text label always travels with the mark
 * (the accessibility label, the headword line, the kanji page), so no meaning is colour-only.
 */
export type LookupProgress =
  | "none"
  | "locked"
  | "lesson"
  | "apprentice"
  | "guru"
  | "master"
  | "enlightened"
  | "burned";

export type LookupSubjectKind = "kanji" | "word";

export interface LookupProgressRequest {
  kind: LookupSubjectKind;
  text: string;
}

export interface LookupProgressItem extends LookupProgressRequest {
  subjectId: number | null;
  progress: LookupProgress;
  label: string;
  srsStage: number;
}

export interface LookupProgressAnswer {
  enabled: boolean;
  syncedAt: number | null;
  items: LookupProgressItem[];
}

/** The pips every mark has. */
export const PIP_COUNT = 5;

/** The strength of each filled pip, left to right: the Analytics SRS ladder. */
export const PIP_STRENGTHS = [0.2, 0.4, 0.6, 0.8, 1] as const;

const LABELS: Record<LookupProgress, string> = {
  none: "Not on WaniKani",
  locked: "Locked",
  lesson: "Lesson pending",
  apprentice: "Apprentice",
  guru: "Guru",
  master: "Master",
  enlightened: "Enlightened",
  burned: "Burned",
};

export function progressLabel(progress: LookupProgress): string {
  return LABELS[progress] ?? LABELS.none;
}

/** How many pips are filled: 1 (Apprentice) to 5 (Burned), 0 for a waiting lesson, -1 for no mark. */
export function filledPips(progress: LookupProgress): number {
  switch (progress) {
    case "lesson":
      return 0;
    case "apprentice":
      return 1;
    case "guru":
      return 2;
    case "master":
      return 3;
    case "enlightened":
      return 4;
    case "burned":
      return 5;
    default:
      return -1;
  }
}

/** Whether the subject gets a mark: locked and not-on-WaniKani draw nothing. */
export function showsMark(progress: LookupProgress): boolean {
  return filledPips(progress) >= 0;
}

/** The strength of pip [index] (0-based) of a mark with [filled] pips filled; 0 for an empty one. */
export function pipStrength(index: number, filled: number): number {
  return index < filled ? PIP_STRENGTHS[Math.min(index, PIP_STRENGTHS.length - 1)] : 0;
}

/** What a screen reader says for a marked subject. */
export function markDescription(progress: LookupProgress): string {
  return `WaniKani: ${progressLabel(progress)}`;
}

/** The label of a tile: the existing action, then the status when there is one. */
export function describeWithProgress(base: string, progress: LookupProgress | undefined): string {
  return progress != null && showsMark(progress) ? `${base}. ${markDescription(progress)}` : base;
}

/** True when [text] has a character a WaniKani kanji or vocabulary word could be written with. */
export function hasIdeograph(text: string): boolean {
  return /[㐀-䶿一-鿿豈-﫿\u{20000}-\u{3134f}]/u.test(text);
}

/** The ideographs of [text], distinct, in order, one entry per code point. */
export function ideographsOf(text: string): string[] {
  const seen = new Set<string>();
  const out: string[] = [];
  for (const character of text) {
    if (hasIdeograph(character) && !seen.has(character)) {
      seen.add(character);
      out.push(character);
    }
  }
  return out;
}

/** What to ask the device for a headword and its kanji; nothing for a kana-only headword. */
export function lookupRequests(headword: string | null, kanji: string[] = []): LookupProgressRequest[] {
  const requests: LookupProgressRequest[] = [];
  if (headword != null && hasIdeograph(headword)) {
    requests.push({kind: "word", text: headword});
  }
  for (const character of kanji) {
    requests.push({kind: "kanji", text: character});
  }
  return requests;
}

export function requestKey(request: LookupProgressRequest): string {
  return `${request.kind}:${request.text}`;
}

/** A copy older than this still marks lookups, and the kanji page says how old it is. */
export const STALE_AFTER_MS = 24 * 60 * 60 * 1000;

export function isStale(syncedAt: number | null, now: number): boolean {
  return syncedAt != null && now - syncedAt > STALE_AFTER_MS;
}

const MONTHS = ["Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec"];

/** "as of 2 Dec, 14:03" in the device's own time zone. */
export function asOfText(syncedAt: number): string {
  const at = new Date(syncedAt);
  const pad = (n: number) => (n < 10 ? `0${n}` : `${n}`);
  return `as of ${at.getDate()} ${MONTHS[at.getMonth()]}, ${pad(at.getHours())}:${pad(at.getMinutes())}`;
}

/**
 * The kanji page's one status line: the group, and - only when the copy is stale - when it is from.
 * Null when there is nothing honest to say (not tracked, or the setting is off).
 */
export function statusLine(
  progress: LookupProgress,
  syncedAt: number | null,
  now: number,
): string | null {
  if (progress === "none") {
    return null;
  }
  const base = `WaniKani: ${progressLabel(progress)}`;
  return isStale(syncedAt, now) && syncedAt != null ? `${base} · ${asOfText(syncedAt)}` : base;
}
