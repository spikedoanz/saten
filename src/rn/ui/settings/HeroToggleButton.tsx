/**
 * Gaten
 * Copyright (C) 2026 Anurag Raut
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

/**
 * The large circular on/off control at the top of a feature page (Live captions, Screen lookup).
 *
 * Off is a filled accent circle with a white label and a soft accent shadow: the one thing to press.
 * On is the surface with a 3dp accent ring, an accent label and a faint accent halo around it. A
 * one-line status sits under the circle. The circle grows with the font scale, so its label is never
 * clipped, and never grows past the content column.
 */
import React, {useEffect} from "react";
import {Text, View, useWindowDimensions} from "react-native";
import Animated, {
  useAnimatedStyle,
  useReducedMotion,
  useSharedValue,
  withTiming,
} from "react-native-reanimated";
import {StatusDot} from "../components";
import {PressableScale, heldTone} from "../PressableScale";
import {BusySpinner} from "../review/review-ui";
import {useTheme} from "../theme";
import {PRESS_EASING_REANIMATED, spacing, typeScale} from "../tokens";

/** The resting diameter at font scale 1 on a phone-width screen. */
const BASE_DIAMETER = 160;
/** The ring the "on" circle wears, in dp. */
const RING_WIDTH = 3;
/** How far the faint "on" halo reaches past the circle, in dp. */
const HALO = 10;
const HALO_MS = 180;

export type HeroStatusTone = "connected" | "warning" | "neutral";

/** [hex] (`#RRGGBB`) at [alpha], for the shadow and halo; any other colour is returned as is. */
function alpha(hex: string, value: number): string {
  const match = /^#([0-9a-f]{6})$/i.exec(hex.trim());
  if (match === null) return hex;
  const n = parseInt(match[1], 16);
  return `rgba(${(n >> 16) & 0xff}, ${(n >> 8) & 0xff}, ${n & 0xff}, ${value})`;
}

/**
 * The circle's diameter for this window: [BASE_DIAMETER] scaled with the font (so a larger label
 * still fits), but never wider than most of the window.
 */
export function heroDiameter(windowWidth: number, fontScale: number): number {
  const scaled = BASE_DIAMETER * Math.max(1, fontScale * 0.9);
  const ceiling = Math.max(120, (windowWidth - 2 * spacing.l) * 0.75);
  return Math.round(Math.min(scaled, ceiling));
}

export function HeroToggleButton({
  on,
  label,
  accessibilityLabel,
  status,
  statusTone = "neutral",
  statusColor,
  busy = false,
  disabled = false,
  onPress,
}: {
  /** Whether the feature is running: decides the circle's look, not the label. */
  on: boolean;
  /** The word inside the circle, e.g. "Start" or "Stop". */
  label: string;
  /** What TalkBack reads for the button, e.g. "Start live captions". */
  accessibilityLabel: string;
  /** The one line under the circle; null shows none. */
  status?: string | null;
  /** The status dot's tone. */
  statusTone?: HeroStatusTone;
  /** Overrides the status text colour, e.g. the error colour. */
  statusColor?: string;
  /** Shows a spinner in place of the label and blocks presses. */
  busy?: boolean;
  disabled?: boolean;
  onPress: () => void;
}) {
  const {colors} = useTheme();
  const {width, fontScale} = useWindowDimensions();
  const reducedMotion = useReducedMotion();
  const diameter = heroDiameter(width, fontScale);
  const inactive = disabled || busy;

  const halo = useSharedValue(on ? 1 : 0);
  useEffect(() => {
    const next = on ? 1 : 0;
    halo.value = reducedMotion
      ? next
      : withTiming(next, {duration: HALO_MS, easing: PRESS_EASING_REANIMATED});
  }, [on, reducedMotion, halo]);
  const haloStyle = useAnimatedStyle(() => ({opacity: halo.value}));

  const fill = on ? colors.surface : colors.actionPrimary;
  const ink = disabled ? colors.onDisabled : on ? colors.accent : colors.onActionPrimary;

  return (
    <View style={{alignItems: "center", gap: spacing.m}}>
      <View
        style={{
          width: diameter + HALO * 2,
          height: diameter + HALO * 2,
          alignItems: "center",
          justifyContent: "center",
        }}
      >
        <Animated.View
          pointerEvents="none"
          style={[
            {
              position: "absolute",
              width: diameter + HALO * 2,
              height: diameter + HALO * 2,
              borderRadius: (diameter + HALO * 2) / 2,
              backgroundColor: alpha(colors.accent, 0.1),
            },
            haloStyle,
          ]}
        />
        <PressableScale
          accessibilityRole="button"
          accessibilityLabel={accessibilityLabel}
          accessibilityState={{disabled: inactive, busy, checked: on}}
          // Busy keeps the circle's own fill (a disabled PressableScale paints the disabled tone), so
          // the press is only ignored rather than the control greyed out.
          disabled={disabled}
          onPress={() => {
            if (!busy) onPress();
          }}
          pressScale={{from: fill, to: heldTone(fill, ink)}}
          style={{
            width: diameter,
            height: diameter,
            borderRadius: diameter / 2,
            backgroundColor: fill,
            borderWidth: on ? RING_WIDTH : 0,
            borderColor: disabled ? colors.disabled : colors.accent,
            alignItems: "center",
            justifyContent: "center",
            paddingHorizontal: spacing.m,
            boxShadow: on || disabled ? undefined : `0px 8px 24px ${alpha(colors.actionPrimary, 0.35)}`,
          }}
        >
          {busy ? (
            <BusySpinner size={28} color={ink} />
          ) : (
            <Text
              numberOfLines={1}
              adjustsFontSizeToFit
              minimumFontScale={0.6}
              style={[typeScale.headline, {color: ink, textAlign: "center"}]}
            >
              {label}
            </Text>
          )}
        </PressableScale>
      </View>
      {status != null && status !== "" && (
        <View
          accessibilityLiveRegion="polite"
          style={{
            flexDirection: "row",
            alignItems: "center",
            justifyContent: "center",
            gap: spacing.s,
            maxWidth: "100%",
          }}
        >
          <StatusDot tone={statusTone} />
          <Text
            style={[
              typeScale.description,
              {color: statusColor ?? colors.onSurfaceVariant, textAlign: "center", flexShrink: 1},
            ]}
          >
            {status}
          </Text>
        </View>
      )}
    </View>
  );
}
