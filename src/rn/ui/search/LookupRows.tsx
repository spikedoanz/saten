/**
 * Gaten
 * Copyright (C) 2026 Anurag Raut
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

/**
 * The pieces every surface that lists or counts the reader's own lookups shares: the compact word
 * row (Home's "Looked up often" and the search screen's "Recently looked up" are the same element,
 * so they are the same component), and the lookup count chip with its 正 tally, which the lookup sheet
 * and Word details both draw under the headword.
 */
import React, {useState, type ReactNode} from "react";
import {
  StyleSheet,
  Text,
  View,
  useWindowDimensions,
  type TextLayoutEvent,
} from "react-native";
import Svg, {Path} from "react-native-svg";
import {useTheme} from "../theme";
import {PressableScale} from "../PressableScale";
import {spacing, typeScale} from "../tokens";
import {displayHeadword, type SearchResult} from "../../native/GatenDict";
import {lookupCountLabel, lookupCountText} from "./frequentLookups";

/** One more thing a row can do, which a screen reader reaches by name from the row's actions. */
export interface LookupRowAction {
  label: string;
  run: () => void;
}

/**
 * One looked-up word: headword over reading, a short gloss, and an optional trailing slot (Home puts
 * the count there). The row body opens the word; the trailing slot is outside the body's press so any
 * buttons in it keep their own targets.
 */
export function LookupWordRow({
  flush = false,
  hit,
  last,
  onPress,
  trailing,
  actions,
  onLongPress,
}: {
  hit: SearchResult;
  flush?: boolean;
  last: boolean;
  onPress: () => void;
  trailing?: ReactNode;
  /**
   * What the row's trailing buttons do, again as the row's own accessibility actions, so a screen
   * reader reaches them from the row as well as from each button.
   */
  actions?: readonly LookupRowAction[];
  /** A shortcut for one of [actions]; never the only way to it. */
  onLongPress?: () => void;
}) {
  const {colors} = useTheme();
  const {fontScale} = useWindowDimensions();
  const headword = displayHeadword(hit);
  // Larger text moves the definition below the word to give it more room to wrap.
  const stacked = fontScale > 1.2;
  const reading = hit.kana[0] ?? "";
  const gloss = hit.glosses[0] ?? "";
  // Android draws the tail ellipsis as U+2026, which this face sets a third of an em above the
  // baseline. Once the platform has reported where it cut the second line, swap that character for
  // three periods, which sit on the baseline and measure a hair narrower, so the cut text and its
  // marker still fit on one line with no second ellipsis.
  const [cutGloss, setCutGloss] = useState<string | null>(null);
  const onGlossLayout = (event: TextLayoutEvent) => {
    if (cutGloss !== null) return;
    const first = event.nativeEvent.lines[0];
    const second = event.nativeEvent.lines[1];
    if (!second) return;
    const cut = second.text.split("…")[0];
    if (cut === second.text) return; // the platform drew no ellipsis: nothing was cut
    setCutGloss(`${first.text.trimEnd()}\n${cut}...`);
  };
  const body = (
    <PressableScale
      accessibilityRole="button"
      accessibilityLabel={`Open ${headword}${reading ? `, ${reading}` : ""}${gloss ? `, ${gloss}` : ""}`}
      onPress={onPress}
      onLongPress={onLongPress}
      accessibilityActions={
        actions?.length ? actions.map((action) => ({name: action.label, label: action.label})) : undefined
      }
      onAccessibilityAction={
        actions?.length
          ? (event) => {
              actions.find((action) => action.label === event.nativeEvent.actionName)?.run();
            }
          : undefined
      }
      style={[
        styles.row,
        flush && styles.flush,
        stacked && styles.rowStacked,
        trailing != null && styles.rowWithTrailing,
      ]}
    >
      <View style={styles.word}>
        <Text numberOfLines={1} style={[typeScale.titleSmall, {color: colors.onSurface}]}>
          {headword}
        </Text>
        {reading ? (
          <Text numberOfLines={1} style={[typeScale.labelMedium, {color: colors.onSurfaceVariant}]}>
            {reading}
          </Text>
        ) : null}
      </View>
      {gloss ? (
        <Text
          numberOfLines={2}
          onTextLayout={onGlossLayout}
          style={[
            typeScale.bodySmall,
            styles.gloss,
            stacked && styles.glossStacked,
            {color: colors.onSurfaceVariant},
          ]}
        >
          {cutGloss ?? gloss}
        </Text>
      ) : null}
    </PressableScale>
  );
  const rule = !last && {borderBottomWidth: 1, borderBottomColor: colors.outlineVariant};
  if (trailing == null) {
    return <View style={rule || undefined}>{body}</View>;
  }
  return (
    <View style={[styles.withTrailing, rule]}>
      {body}
      <View style={styles.trailing}>{trailing}</View>
    </View>
  );
}

/** The five strokes of 正, in stroke order, in a 20 × 20 box. */
const TALLY_STROKES = ["M3 3H17", "M10 3V17", "M10 10H15", "M5 9V17", "M2 17H18"];

/** 正 as a tally: the first min(count, 5) strokes in the accent, the rest in the fine tone. */
export function TallyMark({count, size = 14}: {count: number; size?: number}) {
  const {colors} = useTheme();
  const filled = Math.min(Math.max(count, 0), TALLY_STROKES.length);
  return (
    <Svg width={size} height={size} viewBox="0 0 20 20" accessible={false}>
      {TALLY_STROKES.map((d, index) => (
        <Path
          key={d}
          d={d}
          stroke={index < filled ? colors.accent : colors.fine}
          strokeWidth={2.2}
          strokeLinecap="round"
          fill="none"
        />
      ))}
    </Svg>
  );
}

/** "4 lookups · 30 days" as a neutral chip under a headword, from the second lookup on. */
export function LookupCountLine({count}: {count: number | null | undefined}) {
  const {colors} = useTheme();
  const text = lookupCountText(count);
  if (text == null || count == null) return null;
  return (
    <View
      accessible
      accessibilityLabel={lookupCountLabel(count)}
      style={[styles.countChip, {backgroundColor: colors.surfaceContainerHighest}]}
    >
      <TallyMark count={count} size={13} />
      <Text style={[typeScale.labelMedium, styles.countText, {color: colors.onSurface}]}>{text}</Text>
    </View>
  );
}

const styles = StyleSheet.create({
  row: {
    minHeight: 58,
    flexDirection: "row",
    alignItems: "center",
    gap: spacing.m,
    paddingHorizontal: spacing.m,
    paddingVertical: spacing.xs,
  },
  flush: {paddingHorizontal: 0},
  rowStacked: {flexDirection: "column", alignItems: "stretch", gap: spacing.xs},
  rowWithTrailing: {flex: 1, minWidth: 0, paddingRight: spacing.s},
  word: {flex: 1, minWidth: 0},
  // The meaning is centred on the row's own height, whatever the left column holds: a word alone, or a
  // word over its reading. In the stacked layout this is the cross axis and the 100 % lane fills it, so
  // nothing moves there.
  gloss: {width: "34%", textAlign: "right", alignSelf: "center"},
  glossStacked: {width: "100%", textAlign: "left"},
  withTrailing: {flexDirection: "row", alignItems: "center"},
  trailing: {flexDirection: "row", alignItems: "center", gap: spacing.xs},
  // Sized to its content: a pill at the headword's left edge, never a full-width band.
  countChip: {
    alignSelf: "flex-start",
    flexDirection: "row",
    alignItems: "center",
    gap: 6,
    marginTop: 10,
    paddingVertical: 5,
    paddingLeft: spacing.s,
    paddingRight: 10,
    borderRadius: 999,
  },
  countText: {fontVariant: ["tabular-nums"]},
});
