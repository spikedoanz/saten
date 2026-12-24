/**
 * Gaten
 * Copyright (C) 2026 Anurag Raut
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

/**
 * The confirmation before a word's notes are deleted from AnkiDroid: the app's [DialogShell], or —
 * in a window no dialog can attach to — the same words and actions drawn in place.
 */
import React from "react";
import {Text, View, useWindowDimensions} from "react-native";
import type {RemovalPlan} from "../../native/GatenAnki";
import {Button, Icon} from "../components";
import {DialogShell} from "../DialogShell";
import {useTheme} from "../theme";
import {shape, spacing, typeScale} from "../tokens";
import {removalCopy} from "./removalCopy";

export function RemoveFromAnkiConfirm({
  plan,
  inline = false,
  onCancel,
  onConfirm,
}: {
  plan: RemovalPlan;
  inline?: boolean;
  onCancel: () => void;
  onConfirm: () => void;
}) {
  const {colors} = useTheme();
  const {fontScale} = useWindowDimensions();
  const copy = removalCopy(plan);
  const stacked = fontScale >= 1.6;
  const body = (
    <View style={{gap: spacing.s}}>
      <Text style={[typeScale.bodyMedium, {color: colors.onSurface}]}>{copy.body}</Text>
      {copy.deck != null && (
        <View
          accessible
          accessibilityLabel={copy.deck.label}
          style={{flexDirection: "row", alignItems: "center", gap: spacing.s}}
        >
          <Icon name="library_books" size={16} color={colors.onSurfaceVariant} />
          <Text numberOfLines={1} style={[typeScale.labelLarge, {color: colors.onSurfaceVariant, flex: 1}]}>
            {copy.deck.names}
          </Text>
        </View>
      )}
    </View>
  );
  const actions = (
    <View
      style={{
        width: "100%",
        flexDirection: stacked ? "column" : "row",
        justifyContent: "flex-end",
        alignItems: stacked ? "stretch" : "center",
        gap: spacing.s,
      }}
    >
      <Button
        variant="text"
        label={copy.confirmLabel == null ? "Close" : "Cancel"}
        onPress={onCancel}
        fullWidth={stacked}
      />
      {copy.confirmLabel != null && (
        <Button
          variant="destructive"
          label={copy.confirmLabel}
          accessibilityHint="Deletes the word from AnkiDroid."
          onPress={onConfirm}
          fullWidth={stacked}
        />
      )}
    </View>
  );
  if (inline) {
    return (
      <View
        accessibilityLiveRegion="polite"
        // The dialog card's own surface, corners and type, edged by a hairline since no scrim sets
        // it apart.
        style={{
          backgroundColor: colors.surface,
          borderWidth: 1,
          borderColor: colors.outlineVariant,
          borderRadius: shape.medium,
          padding: spacing.xl,
          gap: spacing.m,
        }}
      >
        <Text accessibilityRole="header" style={[typeScale.titleLarge, {color: colors.onSurface}]}>
          {copy.title}
        </Text>
        {body}
        {actions}
      </View>
    );
  }
  return (
    <DialogShell title={copy.title} onDismiss={onCancel} scrollBody fitToViewport actions={actions}>
      {body}
    </DialogShell>
  );
}
