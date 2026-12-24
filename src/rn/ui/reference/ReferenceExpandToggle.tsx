/**
 * Gaten
 * Copyright (C) 2026 Anurag Raut
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

/**
 * The one control that opens the rest of a long reference list — senses, alternative meanings,
 * community stories: "Show N more" / "Show fewer" with the disclosure chevron, left-aligned under
 * the list it ends, on a 48 dp target.
 */
import React from "react";
import { StyleSheet, Text } from "react-native";
import { DisclosureChevron } from "../Collapsible";
import { PressableScale } from "../PressableScale";
import { expandToggleLabel } from "../search/meaningList";
import { useTheme } from "../theme";
import { spacing, typeScale } from "../tokens";

export function ReferenceExpandToggle({
  expanded,
  hidden,
  noun,
  onPress,
}: {
  expanded: boolean;
  /** How many rows are behind the toggle. */
  hidden: number;
  /** What they are, as [singular, plural], for the spoken label only. */
  noun?: readonly [string, string];
  onPress: () => void;
}) {
  const { colors } = useTheme();
  return (
    <PressableScale
      accessibilityRole="button"
      accessibilityLabel={expandToggleLabel(expanded, hidden, noun)}
      accessibilityState={{ expanded }}
      onPress={onPress}
      style={styles.toggle}
    >
      <Text style={[typeScale.labelLarge, styles.label, { color: colors.onSurface }]}>
        {expandToggleLabel(expanded, hidden)}
      </Text>
      <DisclosureChevron expanded={expanded} color={colors.onSurface} size={16} />
    </PressableScale>
  );
}

const styles = StyleSheet.create({
  toggle: {
    minHeight: 48,
    flexDirection: "row",
    alignItems: "center",
    gap: spacing.xs,
    alignSelf: "flex-start",
  },
  label: { flexShrink: 1 },
});
