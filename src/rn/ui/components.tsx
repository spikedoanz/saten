/**
 * Gaten
 * Copyright (C) 2026 Anurag Raut
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

/**
 * The shared building blocks the Compose screens had in `ui/components`: the card and the
 * press-scale primitive that drives it, the notice card, the chips, the buttons and the icon
 * glyph. Screens read their colours from `useTheme` and their sizes from `tokens`.
 */
import React from "react";
import {
  Text,
  View,
  type StyleProp,
  type TextStyle,
  type ViewStyle,
} from "react-native";
import Svg, {Path} from "react-native-svg";
import {PressableScale, type PressScale} from "./PressableScale";
import {ICON_PATHS, type IconName} from "./icons";
import {useTheme} from "./theme";
import {
  CARD_ELEVATION,
  shape,
  spacing,
  typeScale,
} from "./tokens";

/** One Material Symbols glyph, drawn at `size` dp in the current colour. */
export function Icon({
  name,
  size = 24,
  color,
}: {
  name: IconName;
  size?: number;
  color: string;
}) {
  const paths = ICON_PATHS[name].d;
  return (
    <Svg width={size} height={size} viewBox="0 -960 960 960">
      {paths.map((d, index) => (
        <Path key={index} d={d} fill={color} />
      ))}
    </Svg>
  );
}

/**
 * The house status dot: 6 dp, rounded, at one of the status tones — `success` for connected,
 * `warning` for attention, the quiet neutral otherwise. Colour alone is never the message (§13):
 * the caller pairs the dot with a word in the same row.
 */
export function StatusDot({tone}: {tone: "connected" | "warning" | "neutral"}) {
  const {colors} = useTheme();
  const color =
    tone === "connected"
      ? colors.success
      : tone === "warning"
        ? colors.warning
        : colors.iconSecondary;
  return <View style={{width: 6, height: 6, borderRadius: 3, backgroundColor: color}} />;
}

/** Flat content surface; screens use spacing and separators to establish grouping. */
export function Card({
  style,
  children,
}: {
  style?: StyleProp<ViewStyle>;
  children: React.ReactNode;
}) {
  const {colors} = useTheme();
  return (
    <View
      style={[
        {
          backgroundColor: colors.surface,
          borderRadius: shape.medium,
          elevation: CARD_ELEVATION,
        },
        style,
      ]}
    >
      {children}
    </View>
  );
}

/** A card that presses down with `pressScale` and opens whatever the page says. */
export function PressableCard({
  onPress,
  disabled,
  accessibilityLabel,
  accessibilityState,
  style,
  children,
}: {
  onPress: () => void;
  disabled?: boolean;
  accessibilityLabel?: string;
  accessibilityState?: {disabled?: boolean; selected?: boolean};
  style?: StyleProp<ViewStyle>;
  children: React.ReactNode;
}) {
  const {colors} = useTheme();
  return (
    <PressableScale
      onPress={onPress}
      disabled={disabled}
      accessibilityRole="button"
      accessibilityLabel={accessibilityLabel}
      accessibilityState={accessibilityState}
      style={[
        {
          backgroundColor: colors.surface,
          borderRadius: shape.medium,
          elevation: CARD_ELEVATION,
        },
        style,
      ]}
    >
      {children}
    </PressableScale>
  );
}

/** A compact label for a status, count or part of speech. */
function ChipBase({
  label,
  background,
  color,
  outlined,
  textStyle = typeScale.labelSmall,
}: {
  label: string;
  background: string;
  color: string;
  outlined?: boolean;
  textStyle?: TextStyle;
}) {
  return (
    <View
      style={[
        {
          backgroundColor: background,
          borderRadius: shape.small,
          paddingHorizontal: spacing.m,
          paddingVertical: spacing.xs,
        },
        outlined ? {borderWidth: 1, borderColor: color} : null,
      ]}
    >
      <Text style={[textStyle, {color}]}>{label}</Text>
    </View>
  );
}

/**
 * A neutral icon tile for a row. Callers may supply semantic status colors for meaningful states.
 */
export function IconBadge({
  name,
  size = 44,
  background,
  color,
  iconSize,
}: {
  name: IconName;
  size?: number;
  background?: string;
  color?: string;
  iconSize?: number;
}) {
  const {colors} = useTheme();
  return (
    <View
      style={{
        width: size,
        height: size,
        borderRadius: shape.brandTile,
        backgroundColor: background ?? colors.surfaceVariant,
        alignItems: "center",
        justifyContent: "center",
      }}
    >
      <Icon
        name={name}
        size={iconSize ?? Math.round(size * 0.5)}
        color={color ?? colors.iconSecondary}
      />
    </View>
  );
}

/**
 * A supporting label over related rows, using the same text rhythm as other metadata.
 */
export function SectionLabel({
  children,
  style,
}: {
  children: string;
  style?: StyleProp<TextStyle>;
}) {
  const {colors} = useTheme();
  return (
    <Text
      style={[
        typeScale.labelSmall,
        {
          color: colors.onSurfaceVariant,
        },
        style,
      ]}
    >
      {children}
    </Text>
  );
}

/**
 * The "common" marker beside a headword: the bare word, because the result card behind it is the
 * only box — a marker in its own fill would be a box inside that box.
 */
export function CommonChip({label = "common"}: {label?: string}) {
  const {colors} = useTheme();
  return <Text style={[typeScale.labelSmall, {color: colors.onSurfaceVariant}]}>{label}</Text>;
}

/** A count or short figure the screens float beside a heading. */
export function CountChip({
  value,
  accessibilityLabel,
}: {
  value: string | number;
  accessibilityLabel?: string;
}) {
  const {colors} = useTheme();
  return (
    <View
      accessible
      accessibilityLabel={accessibilityLabel}
      style={{
        backgroundColor: colors.primaryContainer,
        borderRadius: shape.small,
        paddingHorizontal: spacing.s,
        paddingVertical: 2,
      }}
    >
      <Text style={[typeScale.labelSmall, {color: colors.onPrimaryContainer}]}>
        {String(value)}
      </Text>
    </View>
  );
}

/** A part-of-speech chip: a hairline outline on the surface colour, `labelMedium` text. */
export function OutlinedChip({label}: {label: string}) {
  const {colors} = useTheme();
  return (
    <ChipBase
      label={label}
      background={colors.surface}
      color={colors.onSurfaceVariant}
      textStyle={typeScale.labelMedium}
      outlined
    />
  );
}

/**
 * Shared action control: accent-filled primary, accent-tonal secondary, outlined or text action.
 * Every variant but `destructive` wears the reader's accent — emphasis alone separates them. Minimum heights and
 * vertical padding allow labels to grow with the reader's font size.
 */
export function Button({
  label,
  onPress,
  disabled = false,
  variant = "filled",
  fullWidth = false,
  leading = null,
  accessibilityLabel,
  accessibilityHint,
  pressScale,
  surfaceWhileDisabled = false,
  style,
}: {
  label?: string;
  onPress: () => void;
  disabled?: boolean;
  /** `destructive` is outlined in the error ink, for a press that deletes something. */
  variant?: "filled" | "tonal" | "outlined" | "text" | "destructive";
  fullWidth?: boolean;
  /** Content before the label. A function receives the label's ink, so a spinner matches it on every fill. */
  leading?: React.ReactNode | ((ink: string) => React.ReactNode);
  accessibilityLabel?: string;
  /** What the press does, for a label that does not say it (§13's readable secondary detail). */
  accessibilityHint?: string;
  /** Scale down on press, back up on release, with a held fill; see [PressScale]. */
  pressScale?: PressScale;
  /**
   * Keep the variant's own fill, border and ink while [disabled]. For a control whose label and
   * action change with state — the onboarding flow's primary, which reads "Checking…" between pages
   * — so the surface never flashes away and back. The press is still refused and still announced as
   * disabled; only the colours stay.
   */
  surfaceWhileDisabled?: boolean;
  style?: StyleProp<ViewStyle>;
}) {
  const {colors} = useTheme();
  const bare = variant === "text";
  const dimmed = disabled && !surfaceWhileDisabled;
  const container: ViewStyle = {
    minHeight: bare ? 48 : 52,
    borderRadius: shape.button,
    paddingVertical: bare ? spacing.s : spacing.m,
    paddingHorizontal: bare ? spacing.m : spacing.xl,
    flexDirection: "row",
    alignItems: "center",
    justifyContent: "center",
    gap: spacing.s,
    alignSelf: fullWidth ? ("stretch" as const) : ("auto" as const),
    ...(variant === "filled"
      ? {backgroundColor: dimmed ? colors.disabled : colors.actionPrimary}
      : variant === "tonal"
        ? {
            backgroundColor: dimmed ? colors.disabled : colors.actionSecondary,
          }
      : variant === "outlined" || variant === "destructive"
        ? {
            borderWidth: 1,
            borderColor: dimmed ? colors.disabled : variant === "destructive" ? colors.error : colors.accent,
          }
        : null),
  };
  // Every other variant carries the accent: the filled one as its fill, and the quieter ones as their ink —
  // disabled is the one state that leaves the accent behind, unless the surface is asked to stay.
  const textColor = dimmed
    ? colors.onDisabled
    : variant === "filled"
      ? colors.onActionPrimary
      : variant === "tonal"
        ? colors.onActionSecondary
        : variant === "destructive"
          ? colors.error
          : colors.accent;
  return (
    <PressableScale
      onPress={onPress}
      disabled={disabled}
      accessibilityRole="button"
      accessibilityLabel={accessibilityLabel}
      accessibilityHint={accessibilityHint}
      accessibilityState={{disabled}}
      pressScale={pressScale}
      style={[container, style]}
    >
      {typeof leading === "function" ? leading(textColor) : leading}
      {label != null && (
        <Text style={[typeScale.labelLarge, {color: textColor, flexShrink: 1, textAlign: "center"}]}>{label}</Text>
      )}
    </PressableScale>
  );
}

/**
 * A bare icon button: the given glyph at a 48dp (compact 36dp) touch target.
 *
 * [size] is the glyph's own dp, for the call sites whose Compose icon was not Material's 24: the
 * WaniKani panel's header draws its icons at 20 (18 while compact) inside the same target, as the
 * Kotlin's `WaniKaniDetail` does.
 */
export function IconButton({
  name,
  accessibilityLabel,
  onPress,
  compact = false,
  disabled = false,
  color,
  size = 24,
}: {
  name: IconName;
  accessibilityLabel: string;
  onPress: () => void;
  compact?: boolean;
  disabled?: boolean;
  color?: string;
  size?: number;
}) {
  const {colors} = useTheme();
  const target = compact ? 36 : 48;
  return (
    <PressableScale
      onPress={onPress}
      disabled={disabled}
      accessibilityRole="button"
      accessibilityLabel={accessibilityLabel}
      accessibilityState={{disabled}}
      hitSlop={compact ? 6 : undefined}
      style={{
        width: target,
        height: target,
        borderRadius: target / 2,
        alignItems: "center",
        justifyContent: "center",
        opacity: disabled ? 0.5 : 1,
      }}
    >
      <Icon name={name} size={size} color={color ?? colors.iconSecondary} />
    </PressableScale>
  );
}

/** An informational card: icon, title, body, and an optional action button. */
export function Notice({
  title,
  body,
  icon = "info",
  action,
  style,
}: {
  title: string;
  body?: string;
  icon?: IconName;
  action?: {label: string; onPress: () => void};
  style?: StyleProp<ViewStyle>;
}) {
  const {colors} = useTheme();
  return (
    <View
      style={[
        {
          backgroundColor: colors.surfaceVariant,
          borderRadius: shape.medium,
          padding: spacing.l,
          gap: spacing.s,
        },
        style,
      ]}
    >
      <View style={{flexDirection: "row", gap: spacing.m, alignItems: "flex-start"}}>
        <View style={{marginTop: 2}}>
          <Icon name={icon} color={colors.onSurfaceVariant} />
        </View>
        <View style={{flex: 1, gap: spacing.xs}}>
          <Text style={[typeScale.titleMedium, {color: colors.onSurface}]}>{title}</Text>
          {body != null && (
            <Text style={[typeScale.bodyMedium, {color: colors.onSurfaceVariant}]}>{body}</Text>
          )}
        </View>
      </View>
      {action != null && (
        <Button label={action.label} onPress={action.onPress} />
      )}
    </View>
  );
}

/**
 * The distinct ideographs of [word], in order: one entry per code point that is a Han character,
 * so 𠮷 survives and a kana-only word renders nothing.
 */
const HAN_CODE_POINT = /\p{Script=Han}/u;

export function distinctIdeographs(word: string): string[] {
  const seen = new Set<string>();
  const out: string[] = [];
  for (const character of word) {
    if (!HAN_CODE_POINT.test(character) || seen.has(character)) {
      continue;
    }
    seen.add(character);
    out.push(character);
  }
  return out;
}
