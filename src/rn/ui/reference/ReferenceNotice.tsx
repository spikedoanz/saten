/**
 * Gaten
 * Copyright (C) 2026 Anurag Raut
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

/**
 * A reference page with no page to show: what happened, and — when something can be done about it —
 * the one action that can. A plain line of prose with the action under it, the way the rest of the
 * app states a state that needs something from the reader: no card and no badge, because none of it
 * is content and it must not read as a panel inside the page.
 */
import React from "react";
import { StyleSheet, Text, View } from "react-native";
import { Button } from "../components";
import { useTheme } from "../theme";
import { CONTENT_COLUMN, spacing, typeScale } from "../tokens";

export function ReferenceNotice({
  message,
  action,
}: {
  message: string;
  action?: { label: string; onPress: () => void };
}) {
  const { colors } = useTheme();
  return (
    <View style={styles.notice}>
      <Text style={[typeScale.bodyMedium, { color: colors.onSurfaceVariant }]}>{message}</Text>
      {action != null && (
        <View style={styles.action}>
          <Button variant="outlined" label={action.label} onPress={action.onPress} />
        </View>
      )}
    </View>
  );
}

const styles = StyleSheet.create({
  notice: { ...CONTENT_COLUMN, marginTop: spacing.s, marginBottom: spacing.l },
  action: { marginTop: spacing.m, alignSelf: "flex-start" },
});
