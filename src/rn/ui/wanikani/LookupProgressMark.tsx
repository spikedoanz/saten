import React from "react";
import {Text, View} from "react-native";
import {useTheme} from "../theme";
import {spacing, typeScale} from "../tokens";
import {
  PIP_COUNT,
  filledPips,
  markDescription,
  pipStrength,
  progressLabel,
  showsMark,
  type LookupProgress,
} from "./lookupProgressModel";

/**
 * Five pips in the reader's accent: filled pips (at the Analytics 20/40/60/80/100 % ladder) say how
 * far the subject is, a waiting lesson is five outlines. Draws nothing for a subject that is locked or
 * not on the account. Hidden from accessibility: the label travels with the control that carries it.
 */
export function ProgressPips({
  progress,
  size = 5,
  gap = 3,
}: {
  progress: LookupProgress;
  size?: number;
  gap?: number;
}) {
  const {colors} = useTheme();
  if (!showsMark(progress)) {
    return null;
  }
  const filled = filledPips(progress);
  return (
    <View
      accessibilityElementsHidden
      importantForAccessibility="no-hide-descendants"
      style={{flexDirection: "row", gap}}
    >
      {Array.from({length: PIP_COUNT}, (_, index) => {
        const strength = pipStrength(index, filled);
        return (
          <View
            key={index}
            style={{
              width: size,
              height: size,
              borderRadius: size / 2,
              borderWidth: 1,
              borderColor: strength > 0 ? colors.primary : colors.outline,
              backgroundColor: strength > 0 ? colors.primary : "transparent",
              opacity: strength > 0 ? Math.max(strength, 0.35) : 1,
            }}
          />
        );
      })}
    </View>
  );
}

/** The headword's line: the pips and the group in words, read as one phrase. */
export function ProgressLine({progress}: {progress: LookupProgress}) {
  const {colors} = useTheme();
  if (!showsMark(progress)) {
    return null;
  }
  return (
    <View
      accessible
      accessibilityLabel={markDescription(progress)}
      style={{flexDirection: "row", alignItems: "center", gap: spacing.s, marginTop: spacing.m}}
    >
      <ProgressPips progress={progress} size={7} gap={4} />
      <Text style={[typeScale.labelSmall, {color: colors.onSurfaceVariant}]}>
        {`WaniKani · ${progressLabel(progress)}`}
      </Text>
    </View>
  );
}
