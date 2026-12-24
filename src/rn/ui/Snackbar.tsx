/**
 * Gaten
 * Copyright (C) 2026 Anurag Raut
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

/**
 * The app's one snackbar: one line, an optional action and a close button, floating just above the bottom
 * bar and wearing the bar's own surface. It blocks nothing; the screen that raises it decides when it
 * shows. The in-app update prompt and Home's "Looked up often" (removed / added, with Undo) both use
 * it.
 */
import React from "react";
import {StyleSheet, Text, View} from "react-native";
import Animated, {FadeInDown, FadeOutDown} from "react-native-reanimated";
import {useSafeAreaInsets} from "react-native-safe-area-context";
import {Button, IconButton} from "./components";
import {useTheme} from "./theme";
import {
  BOTTOM_BAR_HEIGHT,
  CONTENT_COLUMN,
  FLOATING_BAR_ELEVATION,
  shape,
  spacing,
  typeScale,
} from "./tokens";

export function Snackbar({
  message,
  action,
  onAction,
  onDismiss,
  animationKey,
}: {
  message: string;
  /** The one action, such as Undo; a snackbar that only reports leaves it out. */
  action?: string;
  onAction?: () => void;
  onDismiss: () => void;
  /** A new key replays the entrance, for a snackbar that now says something else. */
  animationKey?: string;
}) {
  const {colors} = useTheme();
  const insets = useSafeAreaInsets();
  return (
    <View
      pointerEvents="box-none"
      style={[styles.dock, {bottom: insets.bottom + BOTTOM_BAR_HEIGHT + spacing.s}]}
    >
      <Animated.View
        key={animationKey}
        entering={FadeInDown.duration(220)}
        exiting={FadeOutDown.duration(160)}
        accessibilityLiveRegion="polite"
        style={[styles.bar, {backgroundColor: colors.bottom, borderColor: colors.outlineVariant}]}
      >
        <Text style={[typeScale.titleSmall, styles.message, {color: colors.onSurface}]}>{message}</Text>
        {action != null && onAction != null ? (
          <Button label={action} variant="text" onPress={onAction} />
        ) : null}
        <IconButton name="close" size={20} accessibilityLabel="Dismiss" onPress={onDismiss} />
      </Animated.View>
    </View>
  );
}

const styles = StyleSheet.create({
  dock: {position: "absolute", left: 0, right: 0, paddingHorizontal: spacing.contentInset},
  bar: {
    ...CONTENT_COLUMN,
    flexDirection: "row",
    alignItems: "center",
    gap: spacing.xs,
    paddingStart: spacing.l,
    paddingEnd: spacing.xs,
    paddingVertical: spacing.xs,
    borderRadius: shape.medium,
    borderWidth: StyleSheet.hairlineWidth,
    elevation: FLOATING_BAR_ELEVATION,
  },
  message: {flex: 1},
});
