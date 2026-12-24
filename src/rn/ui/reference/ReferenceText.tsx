/**
 * Gaten
 * Copyright (C) 2026 Anurag Raut
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

/**
 * The shared text language of a reference page: a titled section, the accent-coloured value it states, the
 * prose that explains it, a gloss with its notes dimmed, the bulleted rows under a value, and the two
 * shapes a related item takes — a tile for a component and a word for the vocabulary an ideograph
 * appears in. Example sentences live beside it in `ReferenceExamples`.
 *
 * The lesson page's teaching card is the approved reference this copies, so the WaniKani and RTK
 * panels, the lesson, the Anki answer and the word page all state a meaning the same way. The roles come from
 * `typeScale`, never from numbers here.
 */
import React from "react";
import { StyleSheet, Text, View, type StyleProp, type TextStyle } from "react-native";
import { PressableScale } from "../PressableScale";
import { splitParentheticals } from "../search/meaningList";
import { useTheme } from "../theme";
import { parseMnemonic, type MnemonicKind } from "./mnemonic-markup";
import { KANJI_LETTERING, shape, spacing, typeScale } from "../tokens";

/**
 * The top gap of a page's first section. The page's own padding is already above it, so the full
 * between-sections gap would stack a second one on top.
 */
export const FIRST_SECTION_GAP = spacing.s;

/** A titled block: the caption and whatever it introduces, spaced from what is above it. */
export function ReferenceSection({
  title,
  trailing,
  children,
  topGap = spacing.xl,
}: {
  title: string;
  /** Sits at the far end of the caption's line: a count of what the section lists. */
  trailing?: React.ReactNode;
  children: React.ReactNode;
  topGap?: number;
}) {
  const { colors } = useTheme();
  return (
    <View style={{ marginTop: topGap }}>
      <View style={sectionStyles.heading}>
        <Text
          accessibilityRole="header"
          style={[typeScale.labelMedium, { color: colors.onSurfaceVariant }]}
        >
          {title}
        </Text>
        {trailing}
      </View>
      {children}
    </View>
  );
}

const sectionStyles = StyleSheet.create({
  // Wraps rather than clips: at a large font scale the trailing count takes its own line.
  heading: {
    flexDirection: "row",
    flexWrap: "wrap",
    alignItems: "baseline",
    justifyContent: "space-between",
    columnGap: spacing.s,
    marginBottom: spacing.s,
  },
});

/** The value a section states — a meaning or a reading — in the reader's accent colour, as every surface does. */
export function ReferenceValue({
  children,
  style,
}: {
  children: React.ReactNode;
  style?: StyleProp<TextStyle>;
}) {
  const { colors } = useTheme();
  return (
    <Text style={[typeScale.valueLarge, { color: colors.accent }, style]}>
      {children}
    </Text>
  );
}

/** A reading as the value of its section, with whatever plays or qualifies it beside it. */
export function ReferenceReading({
  readings,
  children,
}: {
  readings: readonly string[];
  children?: React.ReactNode;
}) {
  return (
    <View style={readingStyles.row}>
      <ReferenceValue style={readingStyles.value}>{readings.join("・")}</ReferenceValue>
      {children}
    </View>
  );
}

const readingStyles = StyleSheet.create({
  row: { flexDirection: "row", flexWrap: "wrap", alignItems: "center", columnGap: spacing.s },
  value: { flexShrink: 1 },
});

/**
 * One gloss as spans: its plain text, and each parenthetical note dimmed and taken back to the body
 * weight in place — "To go to and from" keeps the ink around it, "(a place)" turns quiet. Place it
 * inside the Text that states the gloss.
 */
export function GlossText({ children }: { children: string }) {
  const { colors } = useTheme();
  return (
    <>
      {splitParentheticals(children).map((run, index) =>
        run.note ? (
          <Text
            key={index}
            style={{ color: colors.onSurfaceVariant, fontWeight: typeScale.bodyMedium.fontWeight }}
          >
            {run.text}
          </Text>
        ) : (
          run.text
        ),
      )}
    </>
  );
}

/** The alternatives under a value, one bulleted row each. */
export function ReferenceBulletList({ children }: { children: React.ReactNode }) {
  return <View style={bulletStyles.list}>{children}</View>;
}

/** An alternative and its dot, the dot centred on the first line of the text rather than the block. */
export function ReferenceBulletRow({ children }: { children: React.ReactNode }) {
  const { colors } = useTheme();
  return (
    <View style={bulletStyles.row}>
      <View style={[bulletStyles.dot, { backgroundColor: `${colors.primary}80` }]} />
      <Text style={[typeScale.bodyMedium, bulletStyles.text, { color: colors.onSurface }]}>
        {children}
      </Text>
    </View>
  );
}

const BULLET_SIZE = 5;

const bulletStyles = StyleSheet.create({
  list: { marginTop: spacing.s },
  row: { flexDirection: "row", alignItems: "flex-start", gap: 10, paddingVertical: 3 },
  dot: {
    width: BULLET_SIZE,
    height: BULLET_SIZE,
    borderRadius: BULLET_SIZE,
    marginTop: (typeScale.bodyMedium.lineHeight - BULLET_SIZE) / 2,
  },
  text: { flex: 1, minWidth: 0 },
});

/**
 * WaniKani's highlight colours, as its own site shows them: radicals blue, kanji pink, vocabulary
 * purple, readings a quiet grey chip. Light mode uses the deeper tone so the word stays legible.
 */
const HIGHLIGHT: Record<MnemonicKind, { dark: string; light: string } | null> = {
  radical: { dark: "#4CC3FF", light: "#0077B8" },
  kanji: { dark: "#FF5CC8", light: "#C2007F" },
  vocabulary: { dark: "#C77DFF", light: "#8A1FD6" },
  reading: { dark: "#E6E6EA", light: "#3A3A42" },
  ja: null,
};

/**
 * Mnemonic prose with the words WaniKani highlights set in a small rounded chip of the same hue on a
 * soft tint. A nested Text span cannot take padding or corners on Android, so each highlight is an
 * inline View carrying its own Text in the paragraph's lettering. Plain text with no markers renders
 * as ordinary text.
 */
export function MnemonicText({
  children,
  style,
  selectable,
}: {
  children: string;
  style?: StyleProp<TextStyle>;
  selectable?: boolean;
}) {
  const { dark, colors } = useTheme();
  // The chip's Text does not inherit from the paragraph (it sits inside a View), so it is handed the
  // paragraph's lettering explicitly, without the paragraph's own margins.
  const {
    margin, marginTop, marginBottom, marginVertical, marginHorizontal, marginLeft, marginRight,
    ...lettering
  } = StyleSheet.flatten(style) ?? {};
  return (
    <Text
      selectable={selectable}
      selectionColor={selectable ? colors.selection : undefined}
      style={style}
    >
      {parseMnemonic(children).map((piece, index) => {
        const tone = piece.kind == null ? null : HIGHLIGHT[piece.kind];
        if (tone == null) return piece.text;
        const color = dark ? tone.dark : tone.light;
        return (
          <View
            key={index}
            style={{
              backgroundColor: color + "24",
              borderRadius: MNEMONIC_CHIP_RADIUS,
              paddingHorizontal: 5,
              transform: [{ translateY: MNEMONIC_CHIP_NUDGE }],
            }}
          >
            <Text style={[lettering, { color }]}>{piece.text}</Text>
          </View>
        );
      })}
    </Text>
  );
}

/** Android sets an inline view's bottom on the text baseline; this drops it back onto the line box. */
const MNEMONIC_CHIP_NUDGE = 5;

/** A highlight chip's corners: rounder than a hard box, well short of a pill. */
const MNEMONIC_CHIP_RADIUS = 6;

/** The prose under a value: a mnemonic, a story, WaniKani's explanation. */
export function ReferenceBody({
  children,
  selectable,
}: {
  children: React.ReactNode;
  selectable?: boolean;
}) {
  const { colors } = useTheme();
  const style = [
    typeScale.bodyMedium,
    { color: colors.onSurfaceVariant, marginTop: spacing.m },
  ];
  if (typeof children === "string") {
    return (
      <MnemonicText selectable={selectable} style={style}>
        {children}
      </MnemonicText>
    );
  }
  return (
    <Text
      selectable={selectable}
      selectionColor={selectable ? colors.selection : undefined}
      style={style}
    >
      {children}
    </Text>
  );
}

/** The wrapping row a set of tiles sits in. */
export function ReferenceTileGroup({ children }: { children: React.ReactNode }) {
  return <View style={tileStyles.group}>{children}</View>;
}

export function ReferenceTile({
  glyph,
  name,
  accessory,
  flat = false,
  selected,
  onPress,
  accessibilityLabel,
  accessibilityHint,
}: {
  glyph?: string | null;
  name?: string | null;
  accessory?: React.ReactNode;
  flat?: boolean;
  selected?: boolean;
  onPress?: () => void;
  accessibilityLabel?: string;
  accessibilityHint?: string;
}) {
  const { colors } = useTheme();
  const isSelected = selected ?? false;
  const textColor = isSelected ? colors.onPrimaryContainer : colors.onSurface;
  const hasGlyph = glyph != null && glyph !== "";
  const hasName = name != null && name !== "";
  const content = (
    <>
      {hasGlyph && (
        <Text
          style={[
            typeScale.valueLarge,
            KANJI_LETTERING,
            { color: textColor },
          ]}
        >
          {glyph}
        </Text>
      )}
      {(hasName || accessory != null) && (
        <View style={tileStyles.detail}>
          {hasName && (
            <Text
              style={[
                typeScale.bodyMedium,
                { color: textColor },
              ]}
            >
              {name}
            </Text>
          )}
          {accessory}
        </View>
      )}
    </>
  );
  const style = [
    tileStyles.tile,
    {
      backgroundColor: isSelected
        ? colors.primaryContainer
        : flat
          ? "transparent"
          : colors.surfaceVariant,
      borderWidth: isSelected || flat ? 1 : 0,
      borderColor: isSelected ? colors.primary : colors.outlineVariant,
    },
  ];
  return onPress == null ? (
    <View style={style}>{content}</View>
  ) : (
    <PressableScale
      onPress={onPress}
      accessibilityRole="button"
      accessibilityLabel={accessibilityLabel}
      accessibilityHint={accessibilityHint}
      accessibilityState={selected !== undefined ? { selected: isSelected } : undefined}
      style={style}
    >
      {content}
    </PressableScale>
  );
}

const tileStyles = StyleSheet.create({
  group: { flexDirection: "row", flexWrap: "wrap", gap: spacing.s },
  tile: {
    minHeight: 48,
    maxWidth: "100%",
    flexDirection: "row",
    alignItems: "center",
    gap: spacing.s,
    paddingHorizontal: spacing.m,
    paddingVertical: spacing.xs,
    borderRadius: shape.small,
  },
  detail: {
    flexShrink: 1,
    minWidth: 0,
    gap: 2,
  },
});

/** A word a kanji is used in: the characters, their reading, and the meaning under them. */
export function ReferenceWord({
  characters,
  reading,
  meaning,
}: {
  characters: string;
  reading?: string | null;
  meaning: string;
}) {
  const { colors } = useTheme();
  return (
    <View style={{ marginTop: spacing.m }}>
      <Text
        style={[
          typeScale.valueLarge,
          KANJI_LETTERING,
          { color: colors.onSurface },
        ]}
      >
        {characters}
        {reading != null && reading !== "" && (
          <Text
            style={[typeScale.bodyMedium, { color: colors.onSurfaceVariant }]}
          >
            {"  " + reading}
          </Text>
        )}
      </Text>
      <Text style={[typeScale.bodyMedium, { color: colors.onSurfaceVariant }]}>
        {meaning}
      </Text>
    </View>
  );
}
