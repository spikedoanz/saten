/**
 * Saten
 * Copyright (C) 2026 Anurag Raut
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

/**
 * The pieces the search surfaces share: the capsule field, the empty prompt, the row list and its
 * cards. They were the Search tab's own file; the Home tab now shows the same field and the same
 * rows inline, so both screens draw from here rather than from two copies. Nothing here holds
 * state — the query, the results and the reading position all live in `searchStore`, and every
 * screen that shows them reads the store in scope: Home's default, or the lookup sheet's own
 * scoped instance while the overlay is up.
 */
import {ProgressPips} from "../wanikani/LookupProgressMark";
import {describeWithProgress, lookupRequests, requestKey} from "../wanikani/lookupProgressModel";
import {useLookupProgress} from "../wanikani/useLookupProgress";
import React, {useMemo, useRef} from "react";
import {
  AppState,
  StyleSheet,
  Text,
  TextInput,
  View,
  useWindowDimensions,
} from "react-native";
import Animated, {
  interpolateColor,
  useAnimatedStyle,
  useReducedMotion,
  useSharedValue,
  withTiming,
} from "react-native-reanimated";
import {Collapsible} from "../Collapsible";
import {CommonChip, Icon, PressableCard} from "../components";
import {InkIcon} from "../InkIcon";
import {PressableScale} from "../PressableScale";
import {useTheme} from "../theme";
import {
  CONTENT_COLUMN,
  contentInsetFor,
  PRESS_EASING_REANIMATED,
  shape,
  spacing,
  typeScale,
} from "../tokens";
import {displayHeadword, type SearchResult} from "../../native/SatenDict";
import * as SatenDict from "../../native/SatenDict";
import {LookupWordRow} from "./LookupRows";
import {SearchArtwork} from "./SearchArtwork";
import * as store from "./searchStore";

/** How long the field's focus ring takes to fade in or out. */
const FOCUS_MS = 150;

/** The empty search's drawing is drawn for this column; wider, and it stops reading as a mark. */
const ART_MAX_WIDTH = 300;

/** One row of the results list: the count, the prefix header, or a hit. */
export type SearchRow =
  | {
      key: "count";
      kind: "count";
      count: number;
      /**
       * The query the visible rows really answer, when that is not the one in the field: typing moves
       * the field at once and the rows only when the lookup lands, so the count line says which search
       * these rows belong to instead of leaving the reader to guess.
       */
      forQuery: string | null;
    }
  | {key: "suggestions-header" | "english-header"; kind: "header"; label: string}
  | {key: string; kind: "hit"; hit: SearchResult};

export function searchRows(state: store.SearchState): SearchRow[] {
  if (state.hits.length === 0) {
    return [];
  }
  const answering = store.normalizeQuery(state.hitsQuery);
  const asked = store.normalizeQuery(state.query);
  const rows: SearchRow[] = [
    {
      key: "count",
      kind: "count",
      count: state.hits.length,
      forQuery: answering.length > 0 && answering !== asked ? answering : null,
    },
  ];
  const japanese = state.hits.filter((hit) => hit.match !== "PREFIX" && hit.match !== "ENGLISH");
  const prefix = state.hits.filter((hit) => hit.match === "PREFIX");
  const english = state.hits.filter((hit) => hit.match === "ENGLISH");
  for (const hit of japanese) {
    rows.push({key: `hit-${hit.id}`, kind: "hit", hit});
  }
  if (prefix.length > 0) {
    rows.push({
      key: "suggestions-header",
      kind: "header",
      label: `Words starting with ${answering}`,
    });
    for (const hit of prefix) {
      rows.push({key: `hit-${hit.id}`, kind: "hit", hit});
    }
  }
  if (english.length > 0) {
    if (japanese.length > 0 || prefix.length > 0) {
      rows.push({
        key: "english-header",
        kind: "header",
        label: "English meanings",
      });
    }
    for (const hit of english) {
      rows.push({key: `hit-${hit.id}`, kind: "hit", hit});
    }
  }
  return rows;
}

export function orderedGlosses(
  hit: Pick<SearchResult, "glosses" | "match" | "matchedSense">,
): string[] {
  if (
    hit.match === "ENGLISH" &&
    hit.matchedSense != null &&
    hit.matchedSense > 0 &&
    hit.matchedSense < hit.glosses.length
  ) {
    return [
      hit.glosses[hit.matchedSense],
      ...hit.glosses.filter((_, index) => index !== hit.matchedSense),
    ];
  }
  return hit.glosses;
}

function escapeRegExp(text: string): string {
  return text.replace(/[.*+?^${}()|[\]\\]/g, "\\$&");
}

function matchRunsWithPattern(
  text: string,
  pattern: RegExp,
): Array<{text: string; matched: boolean}> {
  const runs: Array<{text: string; matched: boolean}> = [];
  let cursor = 0;
  for (const match of text.matchAll(pattern)) {
    const index = match.index ?? 0;
    const matchedText = match[0];
    if (index > cursor) {
      runs.push({text: text.slice(cursor, index), matched: false});
    }
    if (matchedText.length > 0) {
      runs.push({text: matchedText, matched: true});
    }
    cursor = index + matchedText.length;
  }
  if (cursor < text.length) {
    runs.push({text: text.slice(cursor), matched: false});
  }
  return runs;
}

export function splitGlossHighlight(
  text: string,
  query: string,
): Array<{text: string; matched: boolean}> {
  const trimmed = query.trim();
  if (text.length === 0 || trimmed.length === 0) {
    return [{text, matched: false}];
  }
  const tokens = trimmed.match(/[a-z0-9]+(?:'[a-z0-9]+)?/gi) ?? [];
  if (tokens.length === 0) {
    return [{text, matched: false}];
  }
  const phraseBody = tokens.map(escapeRegExp).join("[\\s\\-]+");
  const phrasePattern = new RegExp(`(?<![A-Za-z0-9'])${phraseBody}`, "gi");
  const phraseRuns = matchRunsWithPattern(text, phrasePattern);
  if (phraseRuns.some((run) => run.matched)) {
    return phraseRuns;
  }
  if (tokens.length > 1) {
    const tokenPattern = new RegExp(
      `(?<![A-Za-z0-9'])(?:${tokens.map(escapeRegExp).join("|")})`,
      "gi",
    );
    const tokenRuns = matchRunsWithPattern(text, tokenPattern);
    if (tokenRuns.some((run) => run.matched)) {
      return tokenRuns;
    }
  }
  return [{text, matched: false}];
}

/** One result row: the count line, a prefix header, or the card for a hit. */
export const SearchRowItem = React.memo(function SearchRowItem({
  row,
  onOpen,
  flat = false,
}: {
  row: SearchRow;
  onOpen: (entryId: number) => void;
  /** The hosted list already paints the surface; the card carries it down to the row. */
  flat?: boolean;
}) {
  const {colors} = useTheme();
  if (row.kind === "count") {
    return (
      <Text style={[typeScale.bodySmall, styles.resultCount, {color: colors.onSurfaceVariant}]}>
        {row.forQuery == null ? `${row.count} results` : `${row.count} results for ${row.forQuery}`}
      </Text>
    );
  }
  if (row.kind === "header") {
    return (
      <Text style={[typeScale.titleSmall, styles.header, {color: colors.onSurfaceVariant}]}>
        {row.label}
      </Text>
    );
  }
  return <ResultCard hit={row.hit} onOpen={onOpen} flat={flat} />;
});

/** Stable key extractor so the list does not see a new function every render. */
export const searchRowKey = (row: SearchRow) => row.key;

/**
 * The gap between two rows of the results. A flat list has no card fill to part its rows, so the gap
 * becomes the hairline the sheet's own separators use.
 */
export function SearchRowSeparator({flat = false}: {flat?: boolean}) {
  const {colors} = useTheme();
  if (flat) {
    return (
      <View
        style={{
          borderBottomWidth: StyleSheet.hairlineWidth,
          borderBottomColor: colors.outlineVariant,
        }}
      />
    );
  }
  return <View style={{height: spacing.m}} />;
}

/** How many recently opened words the empty search shows before "Show more". */
const RECENT_SHOWN = 5;

/**
 * The empty search's own content: the words the reader opened lately, as bare rows. Until there are
 * any, the drawing and its caption stand in so the screen is not blank.
 */
export function SearchIdlePrompt({
  onOpenLookup,
  visit,
}: {
  /**
   * Opens a word from the recently-looked-up list. Reopening is not a lookup: the host shows the
   * entry without counting it.
   */
  onOpenLookup: (entry: SearchResult) => void;
  /**
   * For a host that keeps the search screen mounted while it is closed: a new number each time it
   * opens, so the list starts collapsed again.
   */
  visit?: number;
}) {
  const {colors} = useTheme();
  const {width} = useWindowDimensions();
  const recentLookups = useRecentLookups();
  // Nothing until the first read answers: the drawing must not flash up ahead of the list.
  if (recentLookups == null) return null;
  if (recentLookups.length > 0) {
    return <RecentLookupList key={visit} entries={recentLookups} onOpen={onOpenLookup} />;
  }
  // The list already insets itself by the screen's own content inset; the drawing takes what is
  // left of that column, up to the width it is drawn for.
  const inset = contentInsetFor(width);
  const artWidth = Math.min(ART_MAX_WIDTH, width - (inset + spacing.l) * 2);
  return (
    <View style={[styles.prompt, styles.art]}>
      <SearchArtwork width={artWidth} />
      <Text style={[typeScale.bodyMedium, styles.artCaption, {color: colors.onSurfaceVariant}]}>
        Search by kanji, kana, romaji, or an English meaning.
      </Text>
    </View>
  );
}

/** The latest few words, with the older ones behind "Show more". */
function RecentLookupList({
  entries,
  onOpen,
}: {
  entries: SearchResult[];
  onOpen: (entry: SearchResult) => void;
}) {
  const {colors} = useTheme();
  const [expanded, setExpanded] = React.useState(false);
  const latest = entries.slice(0, RECENT_SHOWN);
  const older = entries.slice(RECENT_SHOWN);
  const row = (hit: SearchResult, last: boolean) => (
    <LookupWordRow flush key={hit.id} hit={hit} last={last} onPress={() => onOpen(hit)} />
  );
  return (
    <View style={styles.recentList}>
      {latest.map((hit, index) => row(hit, index === latest.length - 1 && !expanded))}
      {older.length > 0 ? (
        <>
          <Collapsible expanded={expanded}>
            {older.map((hit, index) => row(hit, index === older.length - 1))}
          </Collapsible>
          <PressableScale
            accessibilityRole="button"
            accessibilityLabel={expanded ? "Show fewer recent lookups" : "Show more recent lookups"}
            accessibilityState={{expanded}}
            onPress={() => setExpanded((value) => !value)}
            style={styles.showMore}
          >
            <Text style={[typeScale.labelMedium, {color: colors.accent}]}>
              {expanded ? "Show less" : "Show more"}
            </Text>
          </PressableScale>
        </>
      ) : null}
    </View>
  );
}

/**
 * The entries opened most recently on this device, read when the empty prompt appears and again
 * whenever a word is opened or the app returns to the foreground: the prompt stays mounted behind
 * the entry. Null until the first read answers. A read that fails keeps what was there, or counts as
 * none if there was nothing yet — the prompt still works without it — and says so in the log.
 */
function useRecentLookups(): SearchResult[] | null {
  const [entries, setEntries] = React.useState<SearchResult[] | null>(null);
  React.useEffect(() => {
    // Only the newest read may land: an older one can answer after it.
    let newest = 0;
    const read = () => {
      const ticket = ++newest;
      void SatenDict.recentLookups()
        .then((list) => {
          if (ticket === newest) setEntries(list);
        })
        .catch((error: unknown) => {
          console.warn("Could not read the recent lookups", error);
          if (ticket === newest) setEntries((previous) => previous ?? []);
        });
    };
    read();
    const unsubscribe = SatenDict.onRecentLookupsChanged(read);
    const appState = AppState.addEventListener("change", (status) => {
      if (status === "active") read();
    });
    return () => {
      newest++;
      unsubscribe();
      appState.remove();
    };
  }, []);
  return entries;
}

/**
 * The query field uses the shared control shape and neutral fill. Its quiet border becomes the
 * accent on focus, and focus is still opened only by the reader's own tap.
 */
export function SearchField({
  inputRef,
  query,
  queryLimited,
  onChangeQuery,
  onSearch,
  onFocus,
  onBlur,
  style,
  compact = false,
  flat = false,
}: {
  inputRef: React.RefObject<TextInput | null>;
  query: string;
  queryLimited: boolean;
  onChangeQuery: (text: string) => void;
  onSearch: () => void;
  onFocus?: () => void;
  onBlur?: () => void;
  style?: React.ComponentProps<typeof View>["style"];
  compact?: boolean;
  /** The hosted tree already paints the surface: a hairline rule stands in for the filled shell. */
  flat?: boolean;
}) {
  const {colors} = useTheme();
  const reducedMotion = useReducedMotion();
  const focus = useSharedValue(0);
  // Flat, the resting rule is the surface's own hairline; the accent still arrives on focus.
  const restBorder = flat ? colors.outlineVariant : "transparent";
  const focusRing = useAnimatedStyle(() => ({
    borderColor: interpolateColor(
      focus.value,
      [0, 1],
      [restBorder, colors.accent],
    ),
  }));
  const settle = (target: number) => {
    focus.value = reducedMotion
      ? target
      : withTiming(target, {duration: FOCUS_MS, easing: PRESS_EASING_REANIMATED});
  };
  // Android moves focus to the first text input when the screen above it goes away (the onboarding
  // overlay, for one), which opened the search and keyboard on its own. Focus is honoured only when
  // the reader's own touch on the field came first; any other focus is dropped at once.
  const touched = useRef(false);
  return (
    <View style={style}>
      <Animated.View
        {...({
          onTouchStartCapture: () => {
            touched.current = true;
          },
        } as object)}
        onTouchEnd={() => inputRef.current?.focus()}
        style={[
          styles.fieldShell,
          compact && styles.compactFieldShell,
          flat && styles.flatFieldShell,
          !flat && {backgroundColor: colors.surfaceVariant},
          focusRing,
        ]}
      >
        <InkIcon name="search" color={colors.iconPrimary} />
        <TextInput
          key={colors.accent}
          ref={inputRef}
          value={query}
          onChangeText={onChangeQuery}
          onFocus={() => {
            if (!touched.current) {
              inputRef.current?.blur();
              return;
            }
            settle(1);
            onFocus?.();
          }}
          onBlur={() => {
            touched.current = false;
            settle(0);
            onBlur?.();
          }}
          accessibilityLabel="Search dictionary"
          placeholder="猫, ねこ, neko, cat"
          placeholderTextColor={colors.onSurfaceVariant}
          cursorColor={colors.accent}
          selectionColor={colors.selection}
          selectionHandleColor={colors.accent}
          returnKeyType="search"
          onSubmitEditing={onSearch}
          style={[styles.field, {color: colors.onSurface}]}
          underlineColorAndroid="transparent"
        />
      </Animated.View>
      {queryLimited && (
        <Text style={[typeScale.bodySmall, styles.limitNote, {color: colors.onSurfaceVariant}]}>
          Searches look at the first {store.queryLimitFor(query)} characters.
        </Text>
      )}
    </View>
  );
}

/** One dictionary entry as a card: the headword, its reading, its first glosses and its part of speech. */
export const ResultCard = React.memo(function ResultCard({
  hit,
  onOpen,
  flat = false,
}: {
  hit: SearchResult;
  onOpen: (entryId: number) => void;
  /** The hosted list already paints the surface: the card drops its fill and rounding. */
  flat?: boolean;
}) {
  const {colors} = useTheme();
  const headword = displayHeadword(hit);
  // Where the headword stands on the connected WaniKani account, from the device's local copy. The
  // first frame has no mark; a kana-only or unmatched headword never gets one.
  const requests = useMemo(() => lookupRequests(headword), [headword]);
  const progress = useLookupProgress(requests).items.get(requestKey({kind: "word", text: headword}))?.progress;
  const glossLine = useMemo(() => orderedGlosses(hit).slice(0, 3).join("; "), [hit]);
  const glossRuns = useMemo(
    () => (hit.match === "ENGLISH" ? splitGlossHighlight(glossLine, hit.form) : null),
    [glossLine, hit.form, hit.match],
  );
  return (
    <PressableCard
      accessibilityLabel={describeWithProgress(`Open ${headword}`, progress)}
      onPress={() => onOpen(hit.id)}
      style={[styles.resultCard, flat ? styles.resultCardFlat : {backgroundColor: colors.surfaceVariant}]}
    >
      <View style={styles.resultRow}>
        <View style={styles.resultMain}>
          <View style={styles.headwordRow}>
            <Text numberOfLines={1} style={[typeScale.titleMedium, {color: colors.onSurface}]}>
              {headword}
            </Text>
            {hit.common && <CommonChip />}
            {progress != null && <ProgressPips progress={progress} size={4} gap={2} />}
          </View>
          {hit.kana.length > 0 && (
            <Text
              numberOfLines={1}
              style={[typeScale.bodySmall, styles.line, {color: colors.onSurfaceVariant}]}
            >
              {hit.kana.join("・")}
            </Text>
          )}
          {hit.glosses.length > 0 && (
            <Text
              numberOfLines={2}
              style={[typeScale.bodyMedium, styles.glosses, {color: colors.onSurface}]}
            >
              {glossRuns != null
                ? glossRuns.map((run, index) =>
                    run.matched ? (
                      <Text key={index} style={{color: colors.accent}}>
                        {run.text}
                      </Text>
                    ) : (
                      run.text
                    ),
                  )
                : glossLine}
            </Text>
          )}
          {hit.pos.length > 0 && (
            <View style={styles.metaPill}>
              <Text numberOfLines={1} style={[typeScale.labelSmall, {color: colors.onSurfaceVariant}]}>
                {hit.pos[0]}
              </Text>
            </View>
          )}
          {(hit.match === "NORMALIZED" || hit.match === "LOOSE") && (
            <Text
              numberOfLines={1}
              style={[typeScale.bodySmall, styles.line, {color: colors.accent}]}
            >
              from {hit.form}
            </Text>
          )}
        </View>
        <Icon name="keyboard_arrow_right" color={colors.onSurfaceVariant} />
      </View>
    </PressableCard>
  );
});

/** The box a results list puts its rows in: the app's content column, with the screen's rhythm. */
export const SEARCH_LIST_CONTENT = {
  ...CONTENT_COLUMN,
  paddingHorizontal: spacing.l,
  paddingTop: spacing.m,
  paddingBottom: spacing.xxl,
};

const styles = StyleSheet.create({
  prompt: {padding: spacing.l},
  recentList: {paddingVertical: spacing.l},
  // Starts on the rows' own text edge, with a full-height target.
  showMore: {
    alignSelf: "flex-start",
    minHeight: 48,
    minWidth: 48,
    justifyContent: "center",
  },
  art: {alignItems: "center", paddingTop: spacing.xl},
  artCaption: {marginTop: spacing.m, maxWidth: ART_MAX_WIDTH, textAlign: "center"},
  fieldShell: {
    flexDirection: "row",
    alignItems: "center",
    borderRadius: shape.small,
    borderWidth: 2,
    minHeight: 49,
    gap: spacing.s,
    marginHorizontal: spacing.contentInset,
    marginVertical: 0,
    paddingHorizontal: 15,
  },
  compactFieldShell: {
    minHeight: 52,
    borderRadius: shape.small,
    marginHorizontal: 0,
    marginVertical: 0,
    paddingHorizontal: 15,
    paddingVertical: 0,
    gap: 13,
  },
  // Flat, the field keeps its size and drops to a hairline rule on the surface's own ink.
  flatFieldShell: {
    borderWidth: 0,
    borderBottomWidth: StyleSheet.hairlineWidth,
    borderRadius: 0,
  },
  field: {flex: 1, minWidth: 0, paddingHorizontal: 0, paddingVertical: spacing.m, ...typeScale.bodyMedium},
  limitNote: {marginHorizontal: spacing.xl, marginTop: spacing.xs},
  header: {marginTop: spacing.s},
  resultCount: {marginBottom: spacing.xs},
  resultCard: {borderRadius: shape.small},
  // Flat, the card is a row on the surface: no fill, no rounding, parted from the next by the list's
  // own hairline.
  resultCardFlat: {backgroundColor: "transparent", borderRadius: 0},
  resultRow: {
    flexDirection: "row",
    alignItems: "center",
    paddingVertical: spacing.m,
    paddingHorizontal: spacing.l,
  },
  resultMain: {flex: 1},
  headwordRow: {flexDirection: "row", alignItems: "center", gap: spacing.s},
  // The part of speech is the line of text itself: the card it sits in is the only box.
  metaPill: {alignSelf: "flex-start", marginTop: spacing.xs},
  line: {marginTop: spacing.xs},
  glosses: {marginTop: spacing.s},
});
