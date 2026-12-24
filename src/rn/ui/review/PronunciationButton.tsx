/**
 * Gaten
 * Copyright (C) 2026 Anurag Raut
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

/**
 * The play button beside a vocabulary word's reading: one tap says the word in the reader's voice
 * (Female, Male or Alternate, chosen in WaniKani settings). The recording is fetched once and kept on
 * the device by the native side; this only asks for it, so a word with no recording draws nothing and
 * a recording that cannot be had says so in a quiet line instead of failing silently.
 */
import React, {useEffect, useRef, useState} from "react";
import {StyleSheet, Text, View} from "react-native";
import {spacing, typeScale} from "../tokens";
import {useTheme} from "../theme";
import {IconButton} from "../components";
import * as WaniKani from "../../native/GatenWaniKani";
import type {WaniKaniAudio} from "../../native/GatenWaniKani";

export function PronunciationButton({
  subjectId,
  reading,
  audios,
}: {
  subjectId: number;
  /** The reading being asked or taught, so a recording of that reading is preferred. */
  reading: string | null;
  audios: WaniKaniAudio[] | undefined;
}) {
  const {colors} = useTheme();
  const [problem, setProblem] = useState<string | null>(null);
  const mounted = useRef(true);
  useEffect(() => {
    mounted.current = true;
    return () => {
      mounted.current = false;
      try {
        WaniKani.stopPronunciation();
      } catch {
        // Nothing playing, or no bridge: nothing to stop.
      }
    };
  }, []);
  if (audios == null || audios.length === 0) return null;
  const play = () => {
    setProblem(null);
    WaniKani.playPronunciation(subjectId, reading, audios).then(
      (result) => {
        if (!mounted.current) return;
        if (result.status === "noAudio") setProblem("No recording for this word");
        else if (result.status === "failed") {
          setProblem(
            result.failure === "OFFLINE" ? "Offline — recording not saved yet" : "Couldn't play the recording"
          );
        }
      },
      () => {
        if (mounted.current) setProblem("Couldn't play the recording");
      }
    );
  };
  return (
    <View style={styles.row}>
      <IconButton
        name="volume_up"
        accessibilityLabel="Play pronunciation"
        onPress={play}
        compact
        color={colors.accent}
      />
      {problem != null && (
        <Text
          accessibilityLiveRegion="polite"
          style={[typeScale.bodySmall, {color: colors.onSurfaceVariant, marginLeft: spacing.xs}]}
        >
          {problem}
        </Text>
      )}
    </View>
  );
}

const styles = StyleSheet.create({
  row: {flexDirection: "row", alignItems: "center"},
});
