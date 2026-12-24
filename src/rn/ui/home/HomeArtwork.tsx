/**
 * Gaten
 * Copyright (C) 2026 Anurag Raut
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

import React from "react";
import {View} from "react-native";
import Svg, {Circle, Ellipse, G, Path, Rect, SvgXml} from "react-native-svg";
import {useTheme} from "../theme";
import {homeSvgXml} from "./HomeSvgAssets";
import {BusySpinner} from "../review/review-ui";

type ArtworkSize = {width?: number; height?: number; dark?: boolean};
type MarkProps = {size?: number; dark?: boolean};
export type CatVariant = "default" | "sleeping" | "celebrating" | "happy" | "allDone";
export type WeekdayState = "empty" | "partial" | "checked";
export type StreakDayState = "complete" | "missed" | "today" | "empty" | "unknown" | "upcoming";

/** Renders a supplied XML asset at the requested size; its original viewBox preserves proportions. */
function Artwork({
  name,
  width,
  height,
  dark = false,
}: ArtworkSize & {name: Parameters<typeof homeSvgXml>[0]}) {
  return <SvgXml xml={homeSvgXml(name, dark)} width={width} height={height} />;
}

/**
 * The Anki and WaniKani marks from the approved Ink preview, drawn inside the service tiles.
 */
export function AnkiServiceMark({size = 42}: {size?: number}) {
  return (
    <Svg width={size} height={size} viewBox="0 0 32 32">
      <Path fill="#258ff0" d="m3 13 13-9 13 9-13 9Z" />
      <Path fill="#fff" d="m3 13 13 9 13-9v4l-13 9L3 17Z" />
      <Path fill="#258ff0" d="m3 18 13 9 13-9v4l-13 9L3 22Z" />
      <Path fill="#7ccaff" d="m24 2 1.5 3 3 1-3 1.5-1.5 3-1.5-3-3-1.5 3-1Z" />
    </Svg>
  );
}

export function ToriiServiceMark({size = 42}: {size?: number}) {
  return (
    <Svg width={size} height={size} viewBox="0 0 32 32">
      <Path fill="#ef5376" d="M3 7h26v4H3Z" />
      <Path fill="#e53f65" d="M7 12h18v3H7Z" />
      <Path fill="#dc3158" d="M9 14h4v15H9ZM19 14h4v15h-4Z" />
      <Path fill="#ef5376" d="M6 21h20v3H6Z" />
      <Path fill="#fb90a6" d="m5 9 3-6 3 2-3 5ZM23 5l3-3 3 3-4 4Z" />
    </Svg>
  );
}

export function StreakPowerIcon({size = 24, dark = false}: MarkProps) {
  return <Artwork name="streak_new" width={size} height={size} dark={dark} />;
}

export function ActiveFlameMark({size = 24, dark = false}: MarkProps) {
  return <Artwork name="flame" width={size} height={size} dark={dark} />;
}

/** Draws the streak flame in the current theme's single violet accent color. */
export function StreakFlameMark({width = 24, height = 28}: ArtworkSize) {
  const {colors} = useTheme();
  return (
    <Svg width={width} height={height} viewBox="0 0 24 30">
      <Path d="M14 1C15 7 8 10 9 16c-2-2-3-5-2-8C1 14 2 21 5 25c3 5 12 6 16-2 2-5 0-9-3-13-.1 4-2 6-3 6 2-6-1-11-1-15Z" fill={colors.accent} />
      <Path d="M12 16c1 4-3 5-1 8-3-1-3-4-3-4-4 7 3 10 6 7 3-3 2-7-2-11Z" fill={colors.background} />
    </Svg>
  );
}

export function StreakDayMark({state, size = 29}: MarkProps & {state: StreakDayState}) {
  const {colors} = useTheme();
  const complete = state === "complete";
  const missed = state === "missed";
  const today = state === "today";
  const upcoming = state === "upcoming";
  const fill = complete ? colors.accent : colors.background;
  const stroke = complete || today ? colors.accent : missed ? colors.iconSecondary : colors.outlineVariant;
  const mark = complete ? colors.onActionPrimary : stroke;
  return (
    <Svg width={size} height={size} viewBox="0 0 29 29">
      <Circle cx="14.5" cy="14.5" r="14" fill={fill} stroke={stroke} strokeWidth="1" />
      {complete ? (
        <Path d="m8.5 14.5 4 4 8-9" fill="none" stroke={mark} strokeWidth="2" strokeLinecap="round" strokeLinejoin="round" />
      ) : state === "unknown" || missed ? (
        <Path d="M11.5 14.5h6" stroke={mark} strokeWidth="1.5" strokeLinecap="round" />
      ) : state === "empty" || today || upcoming ? (
        <Circle cx="14.5" cy="14.5" r="2.5" fill={today ? colors.accent : colors.iconSecondary} />
      ) : null}
    </Svg>
  );
}

export function CheckGreenMark({size = 24, dark = false}: MarkProps) {
  return <Artwork name="check_green" width={size} height={size} dark={dark} />;
}

export function CheckPurpleMark({size = 24, dark = false}: MarkProps) {
  return <Artwork name="check_purple" width={size} height={size} dark={dark} />;
}

export function ConnectLinkMark({size = 24}: MarkProps) {
  const {colors} = useTheme();
  return (
    <Svg width={size} height={size} viewBox="0 0 24 24" fill="none">
      <Path
        d="M10 13a5 5 0 0 0 7.54.54l3-3a5 5 0 0 0-7.07-7.07l-1.72.71M14 11a5 5 0 0 0-7.54-.54l-3 3a5 5 0 0 0 7.07 7.07l1.71-.71"
        stroke={colors.accent}
        strokeWidth={2.2}
        strokeLinecap="round"
        strokeLinejoin="round"
      />
    </Svg>
  );
}

/** The pack's weekday icons are complete circular badges, not inner-only marks. */
export function WeekdayMark({
  state,
  size = 32,
  dark = false,
}: MarkProps & {state: WeekdayState}) {
  const name = state === "checked"
    ? "streak_checked"
    : state === "partial"
      ? "streak_partial"
      : "streak_empty";
  return <Artwork name={name} width={size} height={size} dark={dark} />;
}

export function HomeCat({
  celebrating = false,
  variant,
  size = 100,
  dark = false,
}: {
  celebrating?: boolean;
  variant?: CatVariant;
  size?: number;
  dark?: boolean;
}) {
  const name = variant === "allDone"
    ? "cat_all_done"
    : variant === "sleeping"
      ? "cat_3day_sleeping"
      : variant === "celebrating" || celebrating
        ? "cat_5day_celebrating"
        : variant === "happy"
          ? "cat_12day_happy"
          : "cat_12day_default";
  return <Artwork name={name} width={size * 1.125} height={size} dark={dark} />;
}

export function NoStreakArtwork({width = 110, height = 105, dark = false}: ArtworkSize) {
  return <Artwork name="sprout_no_streak" width={width} height={height} dark={dark} />;
}

/**
 * The open history tray shared by the empty, loading and error states; `mark` sits above it. The
 * `backdrop` disc is for a mark that rings it: an open one would leave the disc's notch showing in
 * the tray's top edge.
 */
function RecentTray({mark, backdrop = true}: {mark: React.ReactNode; backdrop?: boolean}) {
  const {colors} = useTheme();
  return (
    <Svg width="100%" height={148} viewBox="0 0 340 148" fill="none" style={{maxWidth: 340}}>
      <Ellipse cx={170} cy={130} rx={65} ry={4} fill={colors.onSurfaceVariant} fillOpacity={0.04} />
      <G stroke={colors.iconSecondary} strokeOpacity={0.5} strokeWidth={1.8} strokeLinecap="round" strokeLinejoin="round">
        <Path d="M112 82l16-27h84l16 27v30a10 10 0 0 1-10 10h-96a10 10 0 0 1-10-10Z" fill={colors.surface} />
        <Path d="M120 82l13-19h74l13 19" fill={colors.surfaceVariant} fillOpacity={0.45} strokeOpacity={0.2} />
        <Path d="M112 82h34c2 12 10 18 24 18s22-6 24-18h34v30a10 10 0 0 1-10 10h-96a10 10 0 0 1-10-10Z" fill={colors.surface} />
        <Path d="M158 111h24" strokeOpacity={0.25} />
      </G>

      {backdrop ? <Circle cx={170} cy={36} r={22} fill={colors.surface} /> : null}
      {mark}
      <Circle cx={98} cy={62} r={4} fill={colors.accent} fillOpacity={0.08} />
      <Circle cx={243} cy={96} r={2.5} fill={colors.iconSecondary} fillOpacity={0.18} />
      <Path d="M238 45h10M243 40v10" stroke={colors.accent} strokeOpacity={0.08} strokeWidth={1.7} strokeLinecap="round" />
    </Svg>
  );
}

/**
 * An open, empty tray under a 正 tally: nothing counted yet. Neutral outlines carry the shape; only
 * the first stroke takes a faint accent, a tally just starting. The strokes are the lookup chip's
 * 20 × 20 正 drawn at twice the size from (150, 14).
 */
export function EmptyFrequentArtwork() {
  const {colors} = useTheme();
  return (
    <RecentTray
      backdrop={false}
      mark={
        <>
          <Circle cx={170} cy={34} r={14} fill={colors.accent} fillOpacity={0.03} />
          <G strokeWidth={1.8} strokeLinecap="round">
            <Path d="M156 20H184" stroke={colors.accent} strokeOpacity={0.45} />
            <Path d="M170 20V48M170 34H180M160 32V48M154 48H186" stroke={colors.iconSecondary} strokeOpacity={0.6} />
          </G>
          <Path d="M170 7V2" stroke={colors.iconSecondary} strokeOpacity={0.12} strokeWidth={1.5} strokeLinecap="round" />
        </>
      }
    />
  );
}

/** The same tray with a warning mark where the history clock sat: "could not be loaded". */
export function RecentErrorArtwork() {
  const {colors} = useTheme();
  return (
    <RecentTray
      mark={
        <>
          <Circle cx={170} cy={36} r={19} stroke={colors.error} strokeOpacity={0.7} strokeWidth={1.8} />
          <Circle cx={170} cy={36} r={14} fill={colors.error} fillOpacity={0.05} />
          <Path d="M170 26v13" stroke={colors.error} strokeOpacity={0.8} strokeWidth={2.2} strokeLinecap="round" />
          <Circle cx={170} cy={45} r={1.6} fill={colors.error} fillOpacity={0.8} />
        </>
      }
    />
  );
}

/** The same tray with the shared spinner turning in the circle where the history clock sat. */
export function RecentLoadingArtwork() {
  return (
    <View style={{width: "100%", maxWidth: 340, height: 148, alignItems: "center"}}>
      <RecentTray mark={null} />
      <View style={{position: "absolute", top: 36 - 11, width: 22, height: 22}}>
        <BusySpinner size={22} />
      </View>
    </View>
  );
}
