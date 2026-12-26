/**
 * Saten
 * Copyright (C) 2026 Anurag Raut
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

/**
 * The review flow's own primitives, drawn from the approved Ink review workflow: the page title, the
 * sub-screen header, the thin progress line, the study row the Anki and WaniKani hubs are both made
 * of, the success check, the pinned action and the rating row.
 *
 * They live here rather than in the shared kit because they are this workflow's visual language —
 * rows separated by hairlines, one dark action, quiet metadata — and because the app's own screens
 * already share the tokens these are built from (`tokens.ts`), so a change to the scale reaches them
 * all. Every measurement is the approved design's, in dp: a 43 dp brand holder at radius 12, one 48 dp
 * art holder at radius 12 for the study rows (90 dp an Anki deck, 110 dp a WaniKani queue, each ended
 * by the one hairline), a 101 dp source row, a 52 dp action at radius 13, a 63 dp nav capsule drawn
 * by `BottomBar`.
 *
 * Motion is the design's own, and only ever the result of something the reader did: a nested screen
 * entering (8 dp horizontally, 70% to full opacity), the progress line moving to its new value, the
 * typed answer shaken once when its answer comes back wrong, and the press feedback every control in
 * the app already answers with (`PressableScale`). All of it is skipped when the system asks for
 * reduced motion.
 */
import React, {useEffect, useRef} from "react";
import {
  StyleSheet,
  Text,
  TextInput,
  View,
  useWindowDimensions,
  type StyleProp,
  type TextInputProps,
  type TextStyle,
  type ViewStyle,
} from "react-native";
import Animated, {
  cancelAnimation,
  Easing as ReanimatedEasing,
  ReduceMotion,
  useAnimatedStyle,
  useReducedMotion,
  useSharedValue,
  withRepeat,
  withSequence,
  withTiming,
} from "react-native-reanimated";
import {InkIcon} from "../InkIcon";
import {Button, Icon} from "../components";
import {PressableScale} from "../PressableScale";
import {ScreenHeader} from "../ScreenHeader";
import {spacing, typeScale} from "../tokens";
import {useTheme} from "../theme";
import {AnkiServiceMark, ToriiServiceMark} from "../home/HomeArtwork";
import type {AnkiReviewButtons} from "../../native/SatenAnki";
import DeckThumbnail from "./DeckThumbnail";
import {answerShake} from "./wanikani-cue";

/** The curve every short Ink transition uses: fast out, settled in — the app's own emphasized one. */
const INK_EASING = ReanimatedEasing.bezier(0.2, 0, 0, 1);

/** How long a nested screen takes to arrive, and how far it travels: 8 dp, per the design. */
const ENTER_MS = 200;
const ENTER_TRAVEL = 8;

/** How long the progress line takes to reach a new value. */
const PROGRESS_MS = 180;

/** How far the typed answer moves on a wrong answer, and how long each leg of the shake takes. */
const SHAKE_TRAVEL = 10;
const SHAKE_STEP_MS = 50;

/** When WaniKani's next reviews come up: a clock time today, and a weekday when it is later. */
export function nextReviewLabel(at: number): string {
  const when = new Date(at);
  const sameDay = when.toDateString() === new Date().toDateString();
  return sameDay
    ? when.toLocaleTimeString([], {hour: "numeric", minute: "2-digit"})
    : when.toLocaleString([], {weekday: "short", hour: "numeric", minute: "2-digit"});
}

/** The page title: the same 35 dp Ink heading Home, Analytics and Settings use. */
export function ScreenTitle({
  children,
  style,
}: {
  children: string;
  style?: StyleProp<TextStyle>;
}) {
  const {colors} = useTheme();
  return (
    <Text
      accessibilityRole="header"
      style={[typeScale.headlineSmall, {color: colors.onSurface}, styles.title, style]}
    >
      {children}
    </Text>
  );
}

/** One short line under a title: what the page is for, in the reader's quiet ink. */
export function ScreenSubtitle({
  children,
  style,
}: {
  children: string;
  style?: StyleProp<TextStyle>;
}) {
  const {colors} = useTheme();
  return (
    <Text style={[typeScale.description, {color: colors.onSurfaceVariant}, styles.subtitle, style]}>
      {children}
    </Text>
  );
}

/** The small caption over a group of rows. */
export function SectionCaption({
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
        typeScale.labelMedium,
        styles.caption,
        {color: colors.onSurfaceVariant, borderBottomColor: colors.outlineVariant},
        style,
      ]}
      accessibilityRole="header"
    >
      {children}
    </Text>
  );
}

/**
 * The brand mark in its own holder: the app's real Anki or WaniKani logo on the service's own tint,
 * which is the one place a brand colour belongs. The tint is read from the canvas rather than from a
 * theme role because it is a brand surface, not an app one.
 *
 * A flat mark drops the holder: a host that already paints the surface — a dialog card — shows the
 * bare logo, at the size and in the colours it draws in either way.
 */
export function BrandTile({
  brand,
  size = 43,
  radius = 12,
  flat = false,
}: {
  brand: "anki" | "wanikani";
  size?: number;
  radius?: number;
  flat?: boolean;
}) {
  const {colors} = useTheme();
  const dark = Number.parseInt(colors.background.slice(1, 3), 16) < 128;
  const background =
    brand === "anki"
      ? dark
        ? "#182D40"
        : "#EAF4FF"
      : dark
        ? "#38212A"
        : "#FFF0F2";
  const glyph = Math.round(size * 0.7);
  return (
    <View
      accessible={false}
      accessibilityElementsHidden
      importantForAccessibility="no-hide-descendants"
      style={[
        styles.tile,
        {width: size, height: size},
        flat ? null : {borderRadius: radius, backgroundColor: background},
      ]}
    >
      {brand === "anki" ? (
        <AnkiServiceMark size={glyph} />
      ) : (
        <ToriiServiceMark size={glyph} />
      )}
    </View>
  );
}

/**
 * The Ink integration row: a brand mark, the service's name, one quiet status line, and the one thing
 * waiting on the right — a count, or the action this state needs. The whole row is the target; there
 * is no button inside it, because the row *is* the button.
 */
export function SourceRow({
  brand,
  title,
  status,
  value,
  valueLabel,
  actionLabel,
  onPress,
  first = false,
  accessibilityLabel,
}: {
  brand: "anki" | "wanikani";
  title: string;
  status: string;
  /** A count for the right-hand side, in the design's numeric step. */
  value?: string | null;
  /** What that count is, under it. */
  valueLabel?: string | null;
  /** What the row does, when there is no count to show instead. */
  actionLabel?: string | null;
  onPress: () => void;
  /** The first row of a group carries the group's top hairline; every row carries its bottom one. */
  first?: boolean;
  accessibilityLabel?: string;
}) {
  const {colors} = useTheme();
  return (
    <PressableScale
      accessibilityRole="button"
      accessibilityLabel={accessibilityLabel ?? `${title}, ${status}`}
      onPress={onPress}
      style={[
        styles.source,
        {
          borderBottomColor: colors.outlineVariant,
          borderTopColor: colors.outlineVariant,
          borderTopWidth: first ? 1 : 0,
        },
      ]}
    >
      <BrandTile brand={brand} />
      <View style={styles.sourceMain}>
        <Text numberOfLines={1} ellipsizeMode="tail" style={[styles.sourceName, {color: colors.onSurface}]}>
          {title}
        </Text>
        <Text numberOfLines={2} style={[typeScale.bodySmall, styles.sourceStatus, {color: colors.onSurfaceVariant}]}>
          {status}
        </Text>
      </View>
      <View style={styles.sourceSide}>
        {value != null ? (
          <>
            <Text numberOfLines={1} style={[styles.sourceValue, {color: colors.onSurface}]}>
              {value}
            </Text>
            {valueLabel != null && (
              <Text numberOfLines={1} style={[styles.sourceValueLabel, {color: colors.onSurfaceVariant}]}>
                {valueLabel}
              </Text>
            )}
          </>
        ) : actionLabel != null ? (
          <Text numberOfLines={2} style={[styles.sourceAction, {color: colors.onSurfaceVariant}]}>
            {actionLabel}
          </Text>
        ) : null}
      </View>
      <InkIcon name="chevron" size={15} color={colors.fine} />
    </PressableScale>
  );
}

/**
 * The header of a step inside the flow: the same shared app bar every pushed screen draws — the way
 * back, the step's name left-aligned at the app's bar type, and, when there is one, the count that
 * belongs to it on the trailing edge. Kept as a thin adapter so the flow's call sites read the same
 * way they always have while the bar itself lives in one place (`ui/ScreenHeader`).
 *
 * The screen supplies the top inset; the shared bar handles horizontal safe areas.
 */
export function SubHeader({
  title,
  right,
  action,
  onBack,
}: {
  title: string;
  right?: string | null;
  /** A control at the trailing edge, after the count. */
  action?: React.ReactNode;
  onBack: () => void;
}) {
  const {colors} = useTheme();
  return (
    <ScreenHeader
      title={title}
      onBack={onBack}
      trailing={
        action != null || right != null ? (
          <>
            {right != null && (
              <Text numberOfLines={1} style={[styles.subHeaderRight, {color: colors.onSurfaceVariant}]}>
                {right}
              </Text>
            )}
            {action}
          </>
        ) : undefined
      }
    />
  );
}

/**
 * The session's progress: a 2 dp hairline the accent fills to the reader's place in the queue. It
 * animates to its new value and never bounces, and it is the only thing on the screen that moves
 * while a card is being answered.
 */
export function ProgressLine({value, height = 2}: {value: number; height?: number}) {
  const {colors} = useTheme();
  const reducedMotion = useReducedMotion();
  const progress = useSharedValue(value);
  const clamped = Math.max(0, Math.min(1, value));

  useEffect(() => {
    progress.value = reducedMotion
      ? clamped
      : withTiming(clamped, {duration: PROGRESS_MS, easing: INK_EASING});
  }, [clamped, progress, reducedMotion]);

  const fill = useAnimatedStyle(() => ({width: `${progress.value * 100}%`}));

  return (
    <View style={styles.progressArea} accessible accessibilityRole="progressbar" accessibilityValue={{min: 0, max: 100, now: Math.round(clamped * 100)}}>
      <View style={[styles.progressTrack, {height, backgroundColor: colors.outlineVariant}]}>
        <Animated.View style={[styles.progressFill, {height, backgroundColor: colors.accent}, fill]} />
      </View>
    </View>
  );
}

/**
 * The one success mark the app draws: a filled disc with a tick on it, at 22 dp. The pair is the
 * reader's chosen accent with the ink that reads on it — the same accent/onPrimary pairing the
 * filled actions and the selected navigation pill are held to — so the mark follows the accent
 * chosen in Settings instead of a fixed status green.
 */
export function SuccessCheck({size = 22}: {size?: number}) {
  const {colors} = useTheme();
  return (
    <View
      accessible={false}
      accessibilityElementsHidden
      importantForAccessibility="no-hide-descendants"
      style={[
        styles.check,
        {
          width: size,
          height: size,
          borderRadius: size / 2,
          backgroundColor: colors.accent,
        },
      ]}
    >
      <Icon name="check" size={size * 0.64} color={colors.onPrimary} />
    </View>
  );
}

/**
 * Two flat figures side by side, split by one vertical hairline — the paired-figure grammar the
 * Analytics page uses, without any card around it. A "—" value means the figure is not known; the
 * optional hint says why, or names the scope the figure covers. A narrow window or large type stacks
 * the pair so no line is clipped.
 */
export function MetricPair({
  metrics,
}: {
  metrics: Array<{value: string; label: string; hint?: string | null}>;
}) {
  const {colors} = useTheme();
  // A narrow window or large type leaves each half-column too little room for its hint to read:
  // the pair then stacks, so every line grows to the full content width and wraps freely.
  const {width, fontScale} = useWindowDimensions();
  const stacked = width < 340 || fontScale >= 1.5;
  return (
    <View style={[styles.metricRow, stacked && styles.metricRowStacked]}>
      {metrics.map((metric, index) => (
        <View
          key={metric.label}
          accessible
          accessibilityLabel={`${
            metric.value === "—" ? "Not available" : metric.value
          }, ${metric.label}${metric.hint == null ? "" : `, ${metric.hint}`}`}
          style={[
            styles.metric,
            !stacked && index > 0 && styles.metricSpaced,
            !stacked && index > 0 && {borderStartColor: colors.outlineVariant},
          ]}
        >
          <Text style={[styles.metricValue, {color: colors.onSurface}]}>{metric.value}</Text>
          <Text numberOfLines={2} style={[styles.metricLabel, {color: colors.onSurfaceVariant}]}>
            {metric.label}
          </Text>
          {metric.hint != null && (
            <Text style={[styles.metricHint, {color: colors.onSurfaceVariant}]}>
              {metric.hint}
            </Text>
          )}
        </View>
      ))}
    </View>
  );
}

/** The study row's chevron, and the width a row without one keeps free for it. */
const CHEVRON_SIZE = 22;

/**
 * The one row both hubs are built from: what the row is about at the leading edge, its name with the
 * lines under it, and — in the trailing lane both providers share — the count with its caption or the
 * green check, then the chevron that says the row leads somewhere. Anki puts deck art here and
 * WaniKani a provider glyph on a neutral holder; only what goes in `art` and how tall the row stands
 * differ. The row is one target and holds no button of its own.
 */
export function StudyRow({
  art,
  holderSurface = false,
  title,
  subline,
  extra = null,
  trailing = null,
  complete = false,
  loading = false,
  minHeight,
  accessibilityLabel,
  disabled = false,
  onPress = null,
  titleSize = 15,
}: {
  /** The leading tile or glyph, drawn by the caller. */
  art: React.ReactNode;
  /** True wraps the art in the 48 dp neutral holder the provider rows use. */
  holderSurface?: boolean;
  title: string;
  subline: string;
  /** The one further line this row has room for, in the `Label · value` grammar. */
  extra?: string | null;
  /** The count and its caption; null when the queue has nothing to count. */
  trailing?: {value: string; label: string} | null;
  complete?: boolean;
  /** True while the row's own action is in flight: a spinner takes the trailing lane's place. */
  loading?: boolean;
  minHeight: number;
  accessibilityLabel: string;
  disabled?: boolean;
  /** Null when the row has nowhere to lead, which is what a cleared or locked queue is. */
  onPress?: (() => void) | null;
  /** WaniKani's rows carry a 17 dp title; Anki's decks keep the list's own 15. */
  titleSize?: number;
}) {
  const {colors} = useTheme();
  const content = (
    <>
      {holderSurface ? (
        <View
          accessible={false}
          accessibilityElementsHidden
          importantForAccessibility="no-hide-descendants"
          style={[styles.studyHolder, {backgroundColor: colors.surfaceVariant}]}
        >
          {art}
        </View>
      ) : (
        art
      )}
      <View style={styles.studyMain}>
        <Text
          numberOfLines={2}
          ellipsizeMode="tail"
          style={[
            styles.studyTitle,
            {fontSize: titleSize, lineHeight: Math.round(titleSize * 1.35), color: colors.onSurface},
          ]}
        >
          {title}
        </Text>
        {subline !== "" && (
          <Text numberOfLines={2} style={[styles.studySubline, {color: colors.onSurfaceVariant}]}>
            {subline}
          </Text>
        )}
        {extra != null && (
          <Text numberOfLines={2} style={[styles.studyExtra, {color: colors.onSurfaceVariant}]}>
            {extra}
          </Text>
        )}
      </View>
      <View style={[styles.studyTrailing, onPress == null && styles.studyTrailingEnd]}>
        {loading ? (
          <BusySpinner size={20} />
        ) : complete ? (
          <SuccessCheck />
        ) : trailing != null ? (
          <Text numberOfLines={1} style={[styles.studyCount, {color: colors.accent}]}>
            {trailing.value}
          </Text>
        ) : null}
        {!complete && !loading && trailing != null && (
          <Text numberOfLines={1} style={[styles.studyCountLabel, {color: colors.onSurfaceVariant}]}>
            {trailing.label}
          </Text>
        )}
      </View>
      {onPress != null && (
        <InkIcon name="chevron" size={CHEVRON_SIZE} color={colors.onSurfaceVariant} />
      )}
    </>
  );
  const rowStyle = [styles.studyRow, {minHeight, borderBottomColor: colors.outlineVariant}];

  if (onPress == null) {
    return (
      <View
        accessible
        accessibilityRole="none"
        accessibilityLabel={accessibilityLabel}
        accessibilityState={loading ? {busy: true} : undefined}
        style={rowStyle}
      >
        {content}
      </View>
    );
  }

  return (
    <PressableScale
      accessibilityRole="button"
      accessibilityLabel={accessibilityLabel}
      accessibilityState={{disabled, busy: loading}}
      disabled={disabled}
      onPress={onPress}
      style={rowStyle}
    >
      {content}
    </PressableScale>
  );
}

/** One deck of the collection: its name, AnkiDroid's own counts, and what is due in it right now. */
export function DeckRow({
  deckId,
  name,
  counts,
  due,
  onPress,
}: {
  deckId: number | string;
  name: string;
  counts: string;
  due: number;
  onPress: () => void;
}) {
  // Nothing due is clear on its own: a deck with no cards left does not need a receipt to say so.
  // A deck with cards due is never called clear.
  const cleared = due === 0;
  return (
    <StudyRow
      art={<DeckThumbnail deckId={deckId} width={48} height={48} />}
      title={name}
      subline={cleared ? "Clear for now" : counts}
      trailing={cleared ? null : {value: String(due), label: "due"}}
      complete={cleared}
      minHeight={90}
      accessibilityLabel={due > 0 ? `${name}, ${due} due, open deck` : `${name}, clear for now, open deck`}
      onPress={cleared ? null : onPress}
    />
  );
}

/**
 * The screen's one dominant action: the shared filled `Button` at the design's 52 dp and 13 dp
 * radius, stretched across its lane. A caller's own geometry — WaniKani's taller 54 dp button, at
 * its own radius — still wins over the base style.
 */
export function FilledAction({
  label,
  onPress,
  disabled,
  style,
}: {
  label: string;
  onPress: () => void;
  disabled?: boolean;
  /** Optional layout adjustment for an action. */
  style?: StyleProp<ViewStyle>;
}) {
  return (
    <Button label={label} onPress={onPress} disabled={disabled} fullWidth style={style} />
  );
}

/** Floating actions above the gesture area; the surrounding space lets content and touches through. */
export function ActionFooter({
  children,
  bottomInset,
  onHeightChange,
}: {
  children: React.ReactNode;
  bottomInset: number;
  onHeightChange: (height: number) => void;
}) {
  return (
    <View
      pointerEvents="box-none"
      onLayout={(event) => onHeightChange(event.nativeEvent.layout.height)}
      style={[styles.footer, {paddingBottom: spacing.s + bottomInset}]}
    >
      {children}
    </View>
  );
}

export interface Rating {
  name: string;
  ease: number;
}

export function ratingsFor(buttonCount: number, mode: AnkiReviewButtons = "FOUR_BUTTONS"): Rating[] {
  const again: Rating = {name: "Again", ease: 1};
  const good: Rating = {name: "Good", ease: 2};
  const easy: Rating = {name: "Easy", ease: 3};
  let all: Rating[];
  switch (Math.min(4, Math.max(2, buttonCount))) {
    case 2:
      all = [again, good];
      break;
    case 3:
      all = [again, good, easy];
      break;
    default:
      all = [
        again,
        {name: "Hard", ease: 2},
        {name: "Good", ease: 3},
        {name: "Easy", ease: 4},
      ];
      break;
  }
  if (mode === "TWO_BUTTONS") {
    return all.filter((rating) => rating.name === "Again" || rating.name === "Good");
  }
  return all;
}

/**
 * The deck's ratings: one row of quiet buttons under the answer, each labelled with the interval the
 * scheduler itself reported for that position, so a tap sends back exactly the rating its interval
 * was computed for. The ink is the reader's accent — the row is the screen's own action, in the same
 * tone as every other button — except "Again", which takes the error ink: it is the one answer that
 * means the card was not known.
 */
export function RatingBar({
  labels,
  enabled,
  mode = "FOUR_BUTTONS",
  onGrade,
}: {
  labels: string[];
  enabled: boolean;
  mode?: AnkiReviewButtons;
  onGrade: (ease: number) => void;
}) {
  const {colors} = useTheme();
  const ratings = ratingsFor(labels.length, mode);
  return (
    <View style={styles.ratingRow}>
      {ratings.map((rating, index) => {
        const isAgain = rating.ease === 1;
        const ink = !enabled
          ? colors.onDisabled
          : isAgain
            ? colors.error
            : colors.accent;
        return (
          <View key={rating.ease} style={[styles.ratingCell, index > 0 && styles.ratingCellSpaced]}>
            <PressableScale
              accessibilityRole="button"
              accessibilityLabel={`${rating.name} ${labels[rating.ease - 1] ?? ""}`.trim()}
              accessibilityState={{disabled: !enabled}}
              disabled={!enabled}
              onPress={() => onGrade(rating.ease)}
              style={[
                styles.ratingButton,
                {
                  backgroundColor: colors.surfaceVariant,
                  borderColor: colors.outlineVariant,
                },
              ]}
            >
              <Text numberOfLines={1} style={[styles.ratingName, {color: ink}]}>
                {rating.name}
              </Text>
              <Text numberOfLines={1} style={[styles.ratingInterval, {color: ink, opacity: 0.75}]}>
                {labels[rating.ease - 1] ?? ""}
              </Text>
            </PressableScale>
          </View>
        );
      })}
    </View>
  );
}

/**
 * The field a WaniKani answer is typed into: the design's own line rather than a box - no top, side or
 * rounded border, no focus ring or background. The answer's own text takes the outcome colour; the
 * line stays an action accent.
 *
 * The line itself is NOT this view's border: [AnswerShake] draws it, in the static view the input
 * moves inside, which is what lets a wrong answer shake the text without the line moving with it.
 * Used without that wrapper the input is just the text and its placeholder.
 */
export const AnswerInput = React.forwardRef<TextInput, TextInputProps>(function AnswerInput(
  props,
  ref,
) {
  const {colors} = useTheme();
  return (
    <TextInput
      key={colors.accent}
      ref={ref}
      {...props}
      placeholderTextColor={props.placeholderTextColor ?? colors.onSurfaceVariant}
      cursorColor={props.cursorColor ?? colors.accent}
      selectionColor={props.selectionColor ?? colors.selection}
      selectionHandleColor={props.selectionHandleColor ?? colors.accent}
      underlineColorAndroid="transparent"
      style={[styles.input, {color: colors.onSurface}, props.style]}
    />
  );
});

/**
 * The one line of feedback an answer gets: what happened, and — when the answer was wrong — what the
 * right one was. Colour is never the only signal; the words say it too. It holds still: the answer
 * the reader got wrong is what moves, so the verdict that names the mistake stays put and readable.
 */
export function Feedback({
  tone,
  text,
  centered = false,
}: {
  tone: "right" | "wrong";
  text: string;
  centered?: boolean;
}) {
  const {colors} = useTheme();
  return (
    <Text
      accessibilityLiveRegion="polite"
      style={[
        styles.feedback,
        centered && styles.feedbackCentered,
        {color: tone === "right" ? colors.success : colors.error},
      ]}
    >
      {text}
    </Text>
  );
}

/**
 * The answer field: the stroke it sits on, and the answer's own text, shaken once when that answer is
 * judged wrong.
 *
 * Only the text moves. The stroke is this component's own static view - the input is translated
 * inside it - so the line the reader typed on, and the verdict under it, both hold still while the
 * thing they got wrong moves: the answer, not the frame around it.
 *
 * It wraps [AnswerInput] rather than the input shaking itself, so the field keeps one identity - and
 * so its focus and keyboard - across the shake. It shakes on [shakeKey] changing to a key it has not
 * shaken for, and holds still for every other render: a keystroke in the retry a wrong answer opens,
 * or the correct answer that follows, which clears the key. A caller showing a wrong answer it did
 * not just judge - a session resumed as it is - passes no key, and the field arrives still. The
 * system's reduced-motion setting turns the shake off like every other motion here; the words and
 * the colour still say what happened.
 */
export function AnswerShake({
  shakeKey,
  children,
}: {
  /** Identifies the wrong answer this field holds: a new one shakes, the same one never does. */
  shakeKey: string | null;
  children: React.ReactNode;
}) {
  const {colors} = useTheme();
  const reducedMotion = useReducedMotion();
  const offset = useSharedValue(0);
  const shaken = useRef<string | null>(null);

  useEffect(() => {
    const previous = shaken.current;
    shaken.current = shakeKey;
    if (!answerShake(previous, shakeKey) || reducedMotion) {
      offset.value = 0;
      return;
    }
    offset.value = withSequence(
      withTiming(-SHAKE_TRAVEL, {duration: SHAKE_STEP_MS, easing: INK_EASING}),
      withTiming(SHAKE_TRAVEL, {duration: SHAKE_STEP_MS * 2, easing: INK_EASING}),
      withTiming(0, {duration: SHAKE_STEP_MS, easing: INK_EASING})
    );
  }, [shakeKey, reducedMotion, offset]);

  const shake = useAnimatedStyle(() => ({transform: [{translateX: offset.value}]}));

  return (
    <View style={styles.answerStroke}>
      <Animated.View style={[styles.answerShake, shake]}>{children}</Animated.View>
      {/* Over the field's last 2 dp rather than a border under them: the stroke must not add height,
          or the whole block below it would ride 2 dp up from where the design puts it. */}
      <View style={[styles.answerStrokeLine, {backgroundColor: colors.accent}]} />
    </View>
  );
}

/**
 * A screen with nothing to show yet: a loading state, an empty queue, a failure, or the connection
 * state. One mark, a title, one short paragraph, and the actions that answer it — centred, with no
 * card around it, because there is no content here for a surface to hold.
 */
export function StateBlock({
  mark,
  title,
  body,
  note,
  children,
}: {
  /** The mark above the title: a brand tile, or the state's own glyph. */
  mark?: React.ReactNode;
  title: string;
  body?: string;
  note?: string;
  children?: React.ReactNode;
}) {
  const {colors} = useTheme();
  return (
    <View style={styles.stateBlock}>
      {mark != null && <View style={styles.stateMark}>{mark}</View>}
      <Text style={[styles.stateTitle, {color: colors.onSurface}]}>{title}</Text>
      {body != null && (
        <Text style={[typeScale.description, styles.stateBody, {color: colors.onSurfaceVariant}]}>
          {body}
        </Text>
      )}
      {note != null && (
        <Text style={[typeScale.bodySmall, styles.stateNote, {color: colors.onSurfaceVariant}]}>
          {note}
        </Text>
      )}
      {children != null && <View style={styles.stateActions}>{children}</View>}
    </View>
  );
}

/** One quiet chip, for a state that is a fact rather than an action: `Not connected`. */
export function StateChip({label}: {label: string}) {
  const {colors} = useTheme();
  return (
    <View style={[styles.chip, {borderColor: colors.outlineVariant}]}>
      <Text style={[typeScale.bodySmall, {color: colors.onSurfaceVariant}]}>{label}</Text>
    </View>
  );
}

/**
 * The busy row's spinner. The native `ActivityIndicator` is an Android `ProgressBar`; when the
 * system animator duration scale is 0 it falls back to the platform's static refresh-arrow vector.
 * This ring is drawn and rotated by Reanimated, so it keeps a circular loading shape independently
 * of that platform fallback.
 *
 * Sized by the style's own 16 dp unless a caller asks for another one: the review flow's rows are
 * the default, and the search notice's 24 dp glyph column asks for a ring that sits inside it.
 */
export function BusySpinner({size, color}: {size?: number; color?: string} = {}) {
  const {colors} = useTheme();
  const spin = useSharedValue(0);
  useEffect(() => {
    spin.value = 0;
    spin.value = withRepeat(
      withTiming(1, {
        duration: 900,
        easing: ReanimatedEasing.linear,
        reduceMotion: ReduceMotion.Never,
      }),
      -1,
      false
    );
    return () => cancelAnimation(spin);
  }, [spin]);
  const rotation = useAnimatedStyle(() => ({
    transform: [{rotate: `${spin.value * 360}deg`}],
  }));
  return (
    <Animated.View
      pointerEvents="none"
      accessibilityRole="progressbar"
      style={[
        styles.busySpinner,
        size != null && {width: size, height: size, borderRadius: size / 2},
        {borderColor: color ?? colors.accent, borderTopColor: "transparent"},
        rotation,
      ]}
    />
  );
}

/** "Something is on its way": one small spinner beside its own line, at the layout's own rhythm. */
export function BusyRow({message}: {message: string}) {
  const {colors} = useTheme();
  return (
    <View style={styles.busyRow} accessible accessibilityLabel={message}>
      <BusySpinner />
      <Text style={[typeScale.bodySmall, styles.busyText, {color: colors.onSurfaceVariant}]}>
        {message}
      </Text>
    </View>
  );
}

/**
 * A loading state that stands alone as status text: a small spinner beside plain words, never an
 * ellipsis (the app font sets U+2026 mid-height instead of on the baseline). The same ring and
 * spacing as `BusyRow`, with the text size and outer spacing the caller's line already had.
 */
export function LoadingLine({
  text,
  size = "small",
  style,
}: {
  text: string;
  size?: "small" | "medium";
  style?: StyleProp<ViewStyle>;
}) {
  const {colors} = useTheme();
  return (
    <View
      accessible
      accessibilityRole="progressbar"
      accessibilityLabel={text}
      accessibilityLiveRegion="polite"
      style={[styles.busyRow, style]}
    >
      <BusySpinner />
      <Text
        style={[
          size === "medium" ? typeScale.bodyMedium : typeScale.bodySmall,
          styles.busyText,
          {color: colors.onSurfaceVariant},
        ]}
      >
        {text}
      </Text>
    </View>
  );
}

/**
 * The arrival of a nested screen: 8 dp from the trailing edge, and 70% to full opacity, over the
 * design's 200 ms. It keys on the screen's own identity, so moving between two cards of one session
 * changes nothing here — the design's motion belongs to entering a screen, not to every redraw. A back
 * move enters from the leading edge, which is the same gesture reversed.
 *
 * The first render after mount is not an arrival: this screen was already the one being looked at
 * (the shell mounts every tab's scene up front), so nothing animates until the page key changes.
 */
export function StepEnter({
  pageKey,
  forward,
  children,
}: {
  pageKey: string;
  forward: boolean;
  children: React.ReactNode;
}) {
  const reducedMotion = useReducedMotion();
  const progress = useSharedValue(1);
  const shown = useRef<string | null>(null);

  useEffect(() => {
    if (shown.current === null) {
      shown.current = pageKey;
      return;
    }
    if (shown.current === pageKey) return;
    shown.current = pageKey;
    if (reducedMotion) {
      progress.value = 1;
      return;
    }
    progress.value = 0;
    progress.value = withTiming(1, {duration: ENTER_MS, easing: INK_EASING});
  }, [pageKey, reducedMotion, progress]);

  const style = useAnimatedStyle(() => ({
    opacity: 0.7 + 0.3 * progress.value,
    transform: [{translateX: (1 - progress.value) * (forward ? ENTER_TRAVEL : -ENTER_TRAVEL)}],
  }));

  return <Animated.View style={[styles.enter, style]}>{children}</Animated.View>;
}

const styles = StyleSheet.create({
  title: {marginTop: 23},
  subtitle: {marginTop: 11},
  caption: {marginTop: 34, marginBottom: 10, paddingBottom: 12, borderBottomWidth: 1},
  tile: {alignItems: "center", justifyContent: "center", flexShrink: 0},
  source: {
    flexDirection: "row",
    alignItems: "center",
    minHeight: 101,
    paddingVertical: 19,
    borderBottomWidth: 1,
    width: "100%",
  },
  sourceMain: {flex: 1, minWidth: 0, marginStart: 14},
  sourceName: {...typeScale.titleLarge},
  sourceStatus: {marginTop: 5},
  sourceSide: {alignItems: "flex-end", marginStart: spacing.m},
  sourceValue: {...typeScale.titleLarge},
  sourceValueLabel: {...typeScale.micro},
  sourceAction: {...typeScale.micro, textAlign: "right"},
  // The review's own count/state on the shared app bar's trailing edge, in the flow's quiet tone. It
  // shrinks and ellipsizes rather than pushing the title off at a large font or a long count.
  subHeaderRight: {...typeScale.micro, flexShrink: 1},
  progressArea: {marginTop: 2},
  progressTrack: {height: 2, width: "100%", overflow: "hidden"},
  progressFill: {height: 2},
  check: {alignItems: "center", justifyContent: "center", flexShrink: 0},
  studyRow: {
    flexDirection: "row",
    alignItems: "center",
    gap: spacing.m,
    paddingVertical: spacing.m,
    borderBottomWidth: 1,
    width: "100%",
  },
  studyHolder: {
    width: 48,
    height: 48,
    borderRadius: 12,
    alignItems: "center",
    justifyContent: "center",
    flexShrink: 0,
  },
  studyMain: {flex: 1, minWidth: 0},
  // The row title's size is the caller's — WaniKani's 17 dp, Anki's 15 dp, both drawn at the row's
  // own line height — so the role supplies the weight and the face only; the tracking is the row's.
  studyTitle: {...typeScale.titleMedium, letterSpacing: -0.25},
  studySubline: {...typeScale.bodySmall, marginTop: 3},
  studyExtra: {...typeScale.micro, marginTop: 3},
  studyTrailing: {minWidth: spacing.xl * 2, alignItems: "center", marginStart: spacing.s},
  studyTrailingEnd: {minWidth: 0, alignItems: "flex-end"},
  studyCount: {...typeScale.metric},
  studyCountLabel: {...typeScale.micro, marginTop: 1},
  metricRow: {flexDirection: "row", alignItems: "flex-start", marginTop: spacing.s},
  metricRowStacked: {flexDirection: "column", gap: spacing.l},
  metric: {flex: 1, minWidth: 0},
  // One vertical hairline between the two figures, as the paired figures elsewhere in the app use.
  metricSpaced: {borderStartWidth: 1, paddingStart: spacing.l, marginStart: spacing.l},
  metricValue: {...typeScale.metric},
  metricLabel: {...typeScale.labelMedium, marginTop: 3},
  metricHint: {...typeScale.micro, marginTop: 3},
  footer: {
    position: "absolute",
    bottom: 0,
    left: 0,
    right: 0,
    paddingHorizontal: spacing.contentInset,
    paddingTop: 17,
    width: "100%",
  },
  ratingRow: {flexDirection: "row", width: "100%"},
  ratingCell: {flex: 1, minWidth: 0},
  ratingCellSpaced: {marginStart: 7},
  ratingButton: {
    minHeight: 49,
    borderRadius: 11,
    borderWidth: 1,
    alignItems: "center",
    justifyContent: "center",
    paddingVertical: spacing.s,
    paddingHorizontal: spacing.xs,
  },
  ratingName: {...typeScale.labelMedium},
  ratingInterval: {...typeScale.micro, marginTop: 2},
  input: {
    ...typeScale.headline,
    // The typed answer carries no tracking of its own, so the state title's tightening is cancelled
    // here rather than letting the field's characters crowd as the reader types.
    letterSpacing: 0,
    // The answer is written under the prompt, which is centred: the placeholder, the typed text and the
    // caret of an empty field all centre with it, on the review and the lesson quiz alike.
    textAlign: "center",
    width: "100%",
    minHeight: 62,
    paddingTop: 9,
    paddingBottom: 7,
    paddingHorizontal: 1,
    borderTopWidth: 0,
    borderLeftWidth: 0,
    borderRightWidth: 0,
    borderBottomWidth: 0,
    borderRadius: 0,
  },
  feedback: {...typeScale.bodySmall, minHeight: 21, marginTop: 17},
  feedbackCentered: {textAlign: "center"},
  answerStroke: {width: "100%"},
  answerStrokeLine: {position: "absolute", left: 0, right: 0, bottom: 0, height: 2},
  answerShake: {width: "100%"},
  stateBlock: {alignItems: "center", width: "100%", maxWidth: 300, alignSelf: "center"},
  stateMark: {marginBottom: 21},
  stateTitle: {...typeScale.headline, textAlign: "center"},
  stateBody: {marginTop: 14, textAlign: "center"},
  stateNote: {marginTop: spacing.m, textAlign: "center"},
  stateActions: {marginTop: 21, width: "100%", gap: spacing.m},
  chip: {
    borderWidth: 1,
    borderRadius: 9,
    paddingHorizontal: spacing.m,
    paddingVertical: spacing.s,
    marginTop: 21,
    alignSelf: "center",
  },
  busyRow: {flexDirection: "row", alignItems: "center", minHeight: 21},
  busySpinner: {width: 16, height: 16, borderRadius: 8, borderWidth: 2},
  busyText: {marginStart: spacing.m, flexShrink: 1},
  enter: {flex: 1},
});
