/**
 * Gaten
 * Copyright (C) 2026 Anurag Raut
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

/**
 * The piece of the Analytics page that reads the account's own queue: the hourly forecast. It follows
 * the page's rules — one accent hue at a few strengths, no cards, 1 dp rules, an unknown figure drawn
 * as unknown and never as zero — and is presentational: the numbers and the words come from
 * `model.ts`.
 */
import React from "react";
import {StyleSheet, Text, View} from "react-native";
import Animated, {useAnimatedStyle, type SharedValue} from "react-native-reanimated";
import {useTheme} from "../theme";
import {typeScale} from "../tokens";
import {forecastShare, type Forecast, type ForecastHour} from "./model";

/** The accent strengths a column is drawn at, from the quietest hour to the busiest. */
const FORECAST_INTENSITY = [0.2, 0.42, 0.67, 1] as const;

/** The plot's height in dp, and the shortest a real zero is drawn so it is still a visible hour. */
const PLOT_HEIGHT = 96;
const ZERO_STUB = 2;
/** The outlined box an hour the snapshot does not cover is drawn as. */
const UNKNOWN_HEIGHT = 10;

/** Which of the four strengths a column is: its share of the busiest hour, in quarters. */
export function forecastStrength(share: number): number {
  if (share > 0.75) return FORECAST_INTENSITY[3];
  if (share > 0.5) return FORECAST_INTENSITY[2];
  if (share > 0.25) return FORECAST_INTENSITY[1];
  return FORECAST_INTENSITY[0];
}

function Column({
  hour,
  peak,
  entrance,
}: {
  hour: ForecastHour;
  peak: number;
  entrance: SharedValue<number>;
}) {
  const {colors} = useTheme();
  const share = forecastShare(hour, peak);
  const target =
    share == null ? 0 : share === 0 || hour.count === 0 ? ZERO_STUB : Math.max(ZERO_STUB, share * PLOT_HEIGHT);
  const style = useAnimatedStyle(() => ({height: Math.max(ZERO_STUB, target * entrance.value)}));
  if (share == null) {
    // Not in the snapshot: an outlined, unfilled box. It is the same "unknown" the heatmap draws.
    return (
      <View style={styles.column}>
        <View
          style={[styles.unknown, {borderColor: colors.outlineVariant}]}
          testID="forecast-unknown-hour"
        />
      </View>
    );
  }
  if (hour.count === 0) {
    // A real zero: WaniKani answered the hour and nothing is due. A hairline stub, never absent.
    return (
      <View style={styles.column}>
        <View
          style={[styles.stub, {backgroundColor: colors.outlineVariant}]}
          testID="forecast-zero-hour"
        />
      </View>
    );
  }
  return (
    <View style={styles.column}>
      <Animated.View
        testID="forecast-hour"
        style={[styles.bar, {backgroundColor: colors.accent, opacity: forecastStrength(share)}, style]}
      />
    </View>
  );
}

/**
 * The next 24 hours as 25 columns, the current hour first. Heights are against the busiest known
 * hour, strengths are quarters of it, and an hour the snapshot does not cover is an outlined box.
 */
export function ForecastChart({
  forecast,
  entrance,
}: {
  forecast: Forecast;
  entrance: SharedValue<number>;
}): React.JSX.Element {
  const {colors} = useTheme();
  const peak = forecast.peak?.count ?? 0;
  const ticks = forecast.hours.filter((_, index) => index % 6 === 0);
  const known = forecast.hours.filter((hour) => hour.count != null).length;
  const spoken =
    `Reviews due now and over the next 24 hours: ${forecast.total}${forecast.partial ? " or more" : ""}.` +
    (forecast.hours[0].count != null ? ` ${forecast.hours[0].count} available now.` : "") +
    (forecast.peak != null ? ` Busiest hour ${forecast.peak.clock}, ${forecast.peak.count} reviews.` : "") +
    (forecast.partial ? ` ${forecast.hours.length - known} hours are not in the last read.` : "");
  return (
    <View accessible accessibilityRole="image" accessibilityLabel={spoken}>
      <View style={[styles.plot, {borderBottomColor: colors.outlineVariant}]}>
        {forecast.hours.map((hour) => (
          <Column key={hour.at} hour={hour} peak={peak} entrance={entrance} />
        ))}
      </View>
      <View style={styles.ticks}>
        {ticks.map((hour) => (
          <Text
            key={hour.at}
            numberOfLines={1}
            style={[typeScale.labelSmall, {color: colors.onSurfaceVariant}]}
          >
            {hour.label}
          </Text>
        ))}
      </View>
    </View>
  );
}

const styles = StyleSheet.create({
  plot: {
    height: PLOT_HEIGHT,
    flexDirection: "row",
    alignItems: "flex-end",
    gap: 2,
    borderBottomWidth: 1,
  },
  column: {flex: 1, minWidth: 0, justifyContent: "flex-end", alignItems: "stretch"},
  bar: {width: "100%", borderTopLeftRadius: 2, borderTopRightRadius: 2},
  stub: {width: "100%", height: ZERO_STUB},
  unknown: {width: "100%", height: UNKNOWN_HEIGHT, borderWidth: 1, borderRadius: 2},
  ticks: {flexDirection: "row", justifyContent: "space-between", marginTop: 6},
});
