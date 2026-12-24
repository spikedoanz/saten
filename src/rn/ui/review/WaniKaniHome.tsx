/**
 * Gaten
 * Copyright (C) 2026 Anurag Raut
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

/**
 * WaniKani's two queues, drawn as the very rows Anki's decks are: what the queue is called, how much
 * of it is waiting, and — once it is clear — the success check in the reader's accent. A tap anywhere
 * on a row is the whole action: it opens the review or lesson flow, retries the read that failed, or
 * takes the reader to the connection screen. The header's own Refresh control is the one button the
 * page carries; there is no summary line and no count the hub did not confirm. The reader's level
 * sits quietly across from the page's heading once a snapshot has named it, and is absent until then.
 *
 * Today's two confirmed figures stand above the rows under Today's progress: each count, with its
 * own reason when it cannot be read, over one segmented bar that breaks the day's completed work
 * into reviews and lessons — the two tones keyed by the swatches on the captions themselves, never
 * by a second row of numbers. A zero day draws the bar's neutral track; an unread count draws no
 * bar at all. The available rows keep their confirmed counts and carry the next review, batch or
 * session state as their support line.
 *
 * While the row the reader acted on is still working, that row says what is happening — Opening
 * reviews, Opening lessons, Refreshing — with a spinner, every row goes quiet, and the row's
 * accessibility state is busy. A background re-read does not lock anything: it only adds a quiet
 * quiet "Updating" chip, a spinner beside its words, under the heading. Today's progress stands as the
 * available rows' own placeholders until its first read lands.
 */
import React, {useState} from "react";
import {ScrollView, StyleSheet, Text, View, useWindowDimensions} from "react-native";
import {useSafeAreaInsets} from "react-native-safe-area-context";
import {DialogShell} from "../DialogShell";
import {Icon, IconButton} from "../components";
import {PressableScale} from "../PressableScale";
import {ScreenHeader} from "../ScreenHeader";
import {CONTENT_COLUMN, contentInsetFor, spacing, typeScale} from "../tokens";
import {useTheme} from "../theme";
import {
  MetricPair,
  StackedBar,
  useAnalyticsEntrance,
  type DistributionPart,
} from "../analytics/ink";
import type {WaniKaniHubState} from "./review-store";
import type {WaniKaniLearningPreferences} from "../../native/GatenWaniKani";
import {deriveWaniKaniHub, hubLevelLabel, type HubModuleModel} from "./wanikani-hub-model";
import {BusySpinner, SectionCaption, StudyRow, SuccessCheck} from "./review-ui";
import {ProviderSetupHelp} from "./provider-setup-help";

/**
 * Today's activity fields are optional in the bridge type: an older native side (or a test bridge)
 * may not carry them at all, in which case nothing is claimed about today. `activityDate` stamps the
 * local calendar day the counts belong to, as `YYYY-MM-DD`.
 */

/** The device's local calendar day, in the same `YYYY-MM-DD` form the activity stamp uses. */
function localDayKey(now: Date): string {
  const month = String(now.getMonth() + 1).padStart(2, "0");
  const day = String(now.getDate()).padStart(2, "0");
  return `${now.getFullYear()}-${month}-${day}`;
}

/**
 * The next time or batch a row states in its support line, said the way a sentence is read out:
 * `Next review · In 2 hours` is heard as "next review in 2 hours", and `Next batch · 5 cards` as
 * "next batch 5 cards". A support line that is only progress or an updating queue adds no clause.
 */
function supportClause(line: string | null): string | null {
  if (line == null) return null;
  const [label, value] = line.split(" · ");
  if (value == null) return null;
  if (label === "Next batch") return `next batch ${value}`;
  if (label !== "Next review" && label !== "No reviews due") return null;
  // The cleared row states the time as "Next in 2 hours"; only the value is spoken.
  const said = label === "No reviews due" ? value.replace(/^Next /, "") : value;
  return said === "" ? null : `next review ${said[0].toLowerCase()}${said.slice(1)}`;
}

/**
 * What activating the row really does. A stale row retries the read rather than opening a queue, so
 * it must not be announced as opening one.
 */
function destinationClause(model: HubModuleModel): string | null {
  switch (model.tap) {
    case "reviews":
      return "open reviews";
    case "lessons":
      return "open lessons";
    case "sync":
      return "refresh to update";
    default:
      return null;
  }
}

/** How one row is spoken: its count or its state, the next time it knows of, and where it leads. */
function rowLabel(model: HubModuleModel): string {
  if (model.loading) return `${model.title}, loading`;
  if (model.trailing != null) {
    const clause = supportClause(model.subline) ?? supportClause(model.extra);
    const destination = destinationClause(model);
    return `${model.title}, ${model.trailing.value} ${model.trailing.label}${
      clause == null ? "" : `, ${clause}`
    }${destination == null ? "" : `, ${destination}`}`;
  }
  if (model.complete) {
    const clause = supportClause(model.extra) ?? supportClause(model.subline);
    return `${model.title}, all caught up${clause == null ? "" : `, ${clause}`}`;
  }
  const said = model.subline === "" ? "" : model.subline[0].toLowerCase() + model.subline.slice(1);
  return said === "" ? model.title : `${model.title}, ${said}`;
}

/** The row's own shape while its queue is being read: the geometry, with no number in it yet. */
function HubRowSkeleton({title, minHeight}: {title: string; minHeight: number}) {
  const {colors} = useTheme();
  return (
    <View
      accessible
      accessibilityLabel={`${title}, loading`}
      style={[styles.row, {minHeight, borderBottomColor: colors.outlineVariant}]}
    >
      <View style={[styles.holder, {backgroundColor: colors.surfaceVariant}]} />
      <View style={styles.skeletonMain}>
        <View style={[styles.skeletonTitle, {backgroundColor: colors.surfaceVariant}]} />
        <View style={[styles.skeletonSubline, {backgroundColor: colors.surfaceVariant}]} />
      </View>
      <View style={[styles.skeletonCount, {backgroundColor: colors.surfaceVariant}]} />
    </View>
  );
}

/**
 * Today's two figures while neither has been read yet: the same two sides, hairline and line boxes
 * as the loaded pair (38 dp figure, 5 dp step, 17 dp caption), drawn as the available rows' own
 * quiet placeholders so the numbers land without moving anything.
 */
function TodayMetricsSkeleton() {
  const {colors} = useTheme();
  const bar = {backgroundColor: colors.surfaceVariant};
  return (
    <View
      accessible
      accessibilityLabel="Today’s progress, loading"
      style={styles.skeletonPair}
    >
      <View style={[styles.skeletonSide, styles.skeletonLeft]}>
        <View style={[styles.skeletonFigure, bar]} />
        <View style={[styles.skeletonCaption, bar]} />
      </View>
      <View
        style={[
          styles.skeletonSide,
          styles.skeletonRight,
          {borderLeftWidth: 1, borderLeftColor: colors.outlineVariant},
        ]}
      >
        <View style={[styles.skeletonFigure, bar]} />
        <View style={[styles.skeletonCaption, bar]} />
      </View>
    </View>
  );
}

/** The accent strengths the day's one bar is drawn from — one hue, two weights. */
const TODAY_INTENSITY = [1, 0.42] as const;

export function WaniKaniHome({
  hub,
  busy,
  onBack,
  onStartReviews,
  onStartLessons,
  onRetrySync,
  onConnect,
  onSendWaiting,
  onClearRejected,
}: {
  hub: WaniKaniHubState;
  busy: boolean;
  onBack: () => void;
  onStartReviews: () => void;
  onStartLessons: () => void;
  onRetrySync: () => void;
  onConnect: () => void;
  onSendWaiting?: () => void;
  onClearRejected?: () => void;
}) {
  const {colors} = useTheme();
  const insets = useSafeAreaInsets();
  const {width, fontScale} = useWindowDimensions();
  const inset = contentInsetFor(width);
  // Narrow screens and large type get a taller floor for the row: its lines wrap instead of clipping.
  const stacked = width < 340 || fontScale >= 1.5;
  const [reviews, lessons] = deriveWaniKaniHub(hub);
  const allClear = reviews.complete && lessons.complete;
  const level = hubLevelLabel(hub);
  const [todayHelpOpen, setTodayHelpOpen] = useState(false);
  // The one row action the reader is waiting on. Every row disables while it is in flight, and the
  // row it belongs to shows the spinner and what is happening instead of its standing words.
  const pending = hub.pendingAction ?? null;
  const pendingText =
    pending === "reviews" ? "Opening reviews"
    : pending === "lessons" ? "Opening lessons"
    : pending === "sync" ? "Refreshing"
    : null;
  const locked = busy || pending != null;
  // Answers finished on this device that WaniKani has not heard yet (or has refused): said plainly,
  // so a review is never silently "done" while it is only on the phone.
  const outboxLines: {key: string; text: string; action?: string}[] = [];
  const waiting = hub.outbox?.pending ?? 0;
  if (hub.outbox != null && waiting > 0) {
    outboxLines.push({
      key: "waiting",
      text: hub.outbox.authRejected
        ? `${waiting} ${waiting === 1 ? "answer" : "answers"} waiting to sync. Reconnect WaniKani to send ${waiting === 1 ? "it" : "them"}.`
        : `${waiting} ${waiting === 1 ? "answer" : "answers"} waiting to sync`,
      action: hub.outbox.authRejected ? undefined : "Send now",
    });
  }
  const refused = hub.outbox?.rejected.length ?? 0;
  if (hub.outbox != null && refused > 0) {
    outboxLines.push({
      key: "rejected",
      text: `WaniKani did not accept ${refused} ${refused === 1 ? "answer" : "answers"}: ${hub.outbox.rejected[0].message}`,
      action: "Dismiss",
    });
  }

  // Today's two device-local figures. Each is shown only when the read that produced it succeeded
  // and is stamped with today's own date; anything else is a dash with the reason beside it.
  const prefs: WaniKaniLearningPreferences | null = hub.learningPreferences ?? null;
  const prefsFailed = hub.learningPreferencesFailed === true;
  const storageFailed = prefs?.activityFailure === "STORAGE";
  const datedToday = prefs?.activityDate === localDayKey(new Date());
  const reviewed =
    prefs != null && !prefsFailed && datedToday && !storageFailed && typeof prefs.reviewedToday === "number"
      ? prefs.reviewedToday
      : null;
  const learned =
    prefs != null && !prefsFailed && datedToday && !storageFailed ? prefs.learnedToday : null;
  const hintFor = (known: boolean): string | null => {
    if (prefs == null) return prefsFailed ? "Couldn't read your settings." : "Checking";
    if (storageFailed) return "Couldn't read today's activity.";
    if (!datedToday) return "Not available for today.";
    return known ? null : "Not tracked yet on this device.";
  };
  // Both today counts at once, so the bar below has one honest denominator: the day's completed
  // activity. Either figure unknown means no bar — the metric pair already says why.
  const today =
    reviewed != null && learned != null
      ? {reviewed, learned, total: reviewed + learned}
      : null;
  // The day's one bar, straight under the figures: the same two counts they state, sized by their
  // own share of the completed total. No count is written again on the bar or under it.
  const todayParts: DistributionPart[] =
    today == null
      ? []
      : [
          {key: "reviews", label: "Reviews", count: today.reviewed},
          {key: "lessons", label: "Lessons", count: today.learned},
        ].map((part, index) => ({
          ...part,
          value: String(part.count),
          color: colors.accent,
          opacity: TODAY_INTENSITY[index],
        }));
  // The bar's accessibility label speaks the mix as percentages: one rounding, then its complement,
  // so the two shares never add up to 101.
  const reviewedPercent =
    today != null && today.total > 0 ? Math.round((today.reviewed / today.total) * 100) : 0;
  const learnedPercent = 100 - reviewedPercent;
  // The analytics page's one-shot entrance: the figures sweep in once, when the first of them is
  // actually known, and never replay on a refresh.
  const entrance = useAnalyticsEntrance(reviewed != null || learned != null);
  // Nothing about today has been read yet (and no read has failed): the block is a placeholder, not
  // a pair of dashes. Once a read lands — or fails — the real figures and their reasons take over.
  const todayLoading = prefs == null && !prefsFailed;
  const pressFor = (model: HubModuleModel) => {
    switch (model.tap) {
      case "reviews":
        return onStartReviews;
      case "lessons":
        return onStartLessons;
      case "sync":
        return onRetrySync;
      case "connect":
        return onConnect;
      default:
        return null;
    }
  };

  // One caveat belongs to one snapshot: where both rows carry the same words, the page says them
  // once, under both rows, the way the design draws its own footnote. A caveat only one queue has —
  // a lock reason, a daily-limit read failure — stays with the row it belongs to.
  const sharedCaveat =
    reviews.notice != null && reviews.notice === lessons.notice ? reviews.notice : null;

  const rowFor = (model: HubModuleModel) => {
    // The spinner belongs to the row the reader acted on; a sync in flight shows on the row that
    // asked for the read. Every other row just goes quiet.
    const pendingRow =
      pending != null && (pending === model.id || (pending === "sync" && model.tap === "sync"));
    return (
      <StudyRow
        art={<Icon name={model.icon} size={24} color={colors.accent} />}
        holderSurface
        title={model.title}
        titleSize={17}
        subline={pendingRow && pendingText != null ? pendingText : model.subline}
        extra={model.extra}
        trailing={model.trailing}
        complete={model.complete}
        loading={pendingRow}
        minHeight={stacked ? 118 : 110}
        accessibilityLabel={rowLabel(model)}
        disabled={locked}
        onPress={pressFor(model)}
      />
    );
  };

  const sectionFor = (model: HubModuleModel) => {
    if (model.loading) {
      return <HubRowSkeleton title={model.title} minHeight={stacked ? 118 : 110} />;
    }
    const notice = model.notice;
    return (
      <>
        {rowFor(model)}
        {notice != null && notice !== sharedCaveat && (
          <Text style={[styles.notice, {color: colors.onSurfaceVariant}]}>{notice}</Text>
        )}
      </>
    );
  };

  return (
    <View style={[styles.screen, {backgroundColor: colors.background, paddingTop: insets.top}]}>
      <ScreenHeader
        title="WaniKani"
        onBack={onBack}
        trailing={
          // Refresh is a bare glyph on its own 48 dp target, like the bare help beside it: a
          // refresh in flight quiets the glyph alone, never the help.
          <View style={styles.headerActions}>
            <PressableScale
              accessibilityRole="button"
              accessibilityLabel="Refresh"
              accessibilityState={{disabled: locked}}
              disabled={locked}
              onPress={onRetrySync}
              style={styles.refreshTarget}
            >
              <Icon
                name="refresh"
                size={22}
                color={locked ? colors.onSurfaceVariant : colors.accent}
              />
            </PressableScale>
            {/* The help's own "Open token form" is this hub's own way in: the same step the card
                opens, so the reader lands on the token field rather than being told to find it. */}
            <ProviderSetupHelp provider="wanikani" onOpenTokenForm={onConnect} />
          </View>
        }
      />
      <ScrollView
        showsVerticalScrollIndicator={false}
        contentContainerStyle={[
          styles.body,
          {
            paddingTop: spacing.xl,
            paddingBottom: insets.bottom + spacing.xl,
            paddingLeft: insets.left + inset,
            paddingRight: insets.right + inset,
          },
        ]}
      >
        <View style={styles.content}>
          <View style={styles.titleRow}>
            <Text accessibilityRole="header" style={[typeScale.headlineSmall, {color: colors.onSurface}]}>
              Your study
            </Text>
            {level != null && (
              <Text style={[typeScale.labelMedium, {color: colors.onSurfaceVariant}]}>{level}</Text>
            )}
          </View>
          <Text style={[styles.subtitle, {color: colors.onSurfaceVariant}]}>
            {allClear ? "Everything available is clear for now." : "Choose what to work on next."}
          </Text>
          {pending === "sync" && (
            <Text
              accessibilityLiveRegion="polite"
              style={[styles.subtitle, styles.updating, {color: colors.onSurfaceVariant}]}
            >
              Refreshing
            </Text>
          )}
          {pending !== "sync" && hub.refreshing && !busy && (
            <View
              accessibilityLiveRegion="polite"
              accessible
              accessibilityLabel="Updating"
              style={[styles.updatingChip, {backgroundColor: colors.surfaceVariant}]}
            >
              <BusySpinner size={12} />
              <Text style={[typeScale.bodySmall, {color: colors.onSurfaceVariant}]}>Updating</Text>
            </View>
          )}
          {allClear && (
            <View
              style={styles.caughtUp}
              accessible
              accessibilityLabel="You're all caught up. No reviews or new lessons are waiting."
            >
              <SuccessCheck />
              <Text style={[styles.caughtUpText, {color: colors.onSurfaceVariant}]}>
                You’re all caught up — no reviews or new lessons are waiting.
              </Text>
            </View>
          )}
          {/* Today's progress always stands: a confirmed zero is a real zero, and an unread figure
              keeps its dash and its reason. */}
          <View style={[styles.todayHeading, {borderBottomColor: colors.outlineVariant}]}>
            <SectionCaption style={styles.todayCaption}>Today’s progress</SectionCaption>
            <IconButton
              name="help"
              size={18}
              accessibilityLabel="About today’s activity"
              onPress={() => setTodayHelpOpen(true)}
            />
          </View>
          <View style={styles.todayMetrics}>
            {todayLoading ? (
              <TodayMetricsSkeleton />
            ) : (
            <MetricPair
              left={{
                value: reviewed == null ? "—" : String(reviewed),
                count: reviewed == null ? null : {value: reviewed},
                caption: "Items reviewed",
                swatch: {color: colors.accent, opacity: TODAY_INTENSITY[0]},
                note: hintFor(reviewed != null),
              }}
              right={{
                value: learned == null ? "—" : String(learned),
                count: learned == null ? null : {value: learned},
                caption: "Lessons learned",
                swatch: {color: colors.accent, opacity: TODAY_INTENSITY[1]},
                note: hintFor(learned != null),
              }}
              entrance={entrance}
            />
            )}
          </View>
          {/* The day's completed mix is one segmented bar straight under the figures; the caption
              swatches are its key, so nothing below the bar repeats a count or explains itself. */}
          {today != null && (
            <StackedBar
              segments={todayParts}
              selectedKey={null}
              accessibilityLabel={
                today.total === 0
                  ? "Nothing completed yet today."
                  : `${reviewedPercent}% reviews and ${learnedPercent}% lessons of today’s completed activity.`
              }
              entrance={entrance}
            />
          )}
          <SectionCaption>Available study</SectionCaption>
          {sectionFor(reviews)}
          {sectionFor(lessons)}
          {outboxLines.map((line) => (
            <View key={line.key} style={styles.outboxRow}>
              <Text
                style={[styles.caveat, styles.outboxText, {color: colors.onSurfaceVariant}]}
                accessibilityLiveRegion="polite"
              >
                {line.text}
              </Text>
              {line.action != null && (
                <PressableScale
                  accessibilityRole="button"
                  accessibilityLabel={line.action}
                  onPress={line.key === "rejected" ? onClearRejected : onSendWaiting}
                >
                  <Text style={[styles.caveat, {color: colors.accent}]}>{line.action}</Text>
                </PressableScale>
              )}
            </View>
          ))}
          {sharedCaveat != null && (
            <Text style={[styles.caveat, {color: colors.onSurfaceVariant}]}>{sharedCaveat}</Text>
          )}
        </View>
      </ScrollView>
      {todayHelpOpen && (
        <DialogShell
          title="About today’s activity"
          onDismiss={() => setTodayHelpOpen(false)}
          actions={
            <Text
              accessibilityRole="button"
              onPress={() => setTodayHelpOpen(false)}
              style={[styles.dialogAction, {color: colors.accent}]}
            >
              Close
            </Text>
          }
        >
          <Text style={[styles.dialogParagraph, {color: colors.onSurfaceVariant}]}>
            Counts include distinct items reviewed and lessons learned in Gaten on this device today.
            Repeated reviews of an item count once.
          </Text>
          <Text style={[styles.dialogParagraph, {color: colors.onSurfaceVariant}]}>
            Today resets at local midnight. Review tracking starts with this version; activity from
            WaniKani or other devices is not included.
          </Text>
        </DialogShell>
      )}
    </View>
  );
}

const styles = StyleSheet.create({
  screen: {flex: 1},
  body: {flexGrow: 1},
  content: CONTENT_COLUMN,
  // The bar's trailing group: Refresh then Help, each on its own target, one small step apart so the
  // two never overlap.
  headerActions: {flexDirection: "row", alignItems: "center", gap: spacing.xs},
  // Refresh keeps the 48 dp ring every bar control answers to, drawn bare — no chip, fill, or
  // outline — so it reads exactly like the help beside it.
  refreshTarget: {width: 48, height: 48, borderRadius: 24, alignItems: "center", justifyContent: "center"},
  // The level shares the heading's baseline, so its arrival moves nothing below; where large type
  // leaves no room beside the heading it wraps under it.
  titleRow: {
    flexDirection: "row",
    flexWrap: "wrap",
    alignItems: "baseline",
    justifyContent: "space-between",
    columnGap: spacing.m,
  },
  subtitle: {...typeScale.bodySmall, marginTop: spacing.s},
  updating: {marginTop: 4},
  // The background re-read: a small quiet chip, a spinner beside its own words.
  updatingChip: {
    flexDirection: "row",
    alignItems: "center",
    alignSelf: "flex-start",
    gap: spacing.s,
    marginTop: spacing.s,
    paddingVertical: 4,
    paddingHorizontal: 10,
    borderRadius: 12,
  },
  // Today's placeholder: the loaded pair's geometry (38 dp figure line, 5 dp step, 17 dp caption).
  skeletonPair: {flexDirection: "row", alignItems: "flex-start"},
  skeletonSide: {flex: 1, minWidth: 0},
  skeletonLeft: {paddingRight: 12},
  skeletonRight: {paddingLeft: 18},
  skeletonFigure: {width: 36, height: 26, marginVertical: 6, borderRadius: 5},
  skeletonCaption: {width: "70%", height: 12, marginTop: 5 + 2.5, marginBottom: 2.5, borderRadius: 5},
  // The all-clear state is one flat line, not a surface: the accent check and a quiet sentence.
  caughtUp: {flexDirection: "row", alignItems: "center", gap: spacing.s, marginTop: 22},
  caughtUpText: {...typeScale.bodySmall, flex: 1, minWidth: 0},
  // The Today heading row: the caption's own text stretches, the help target stands beside it, and
  // the row carries the one hairline the SectionCaption used to draw alone. The caption sits on the
  // rule's own baseline — bottom-aligned — so the text keeps the 12 dp gap every other caption has
  // instead of floating in a taller row, and the figures start one step under the rule.
  todayHeading: {
    flexDirection: "row",
    alignItems: "flex-end",
    marginTop: 22,
    paddingBottom: 12,
    borderBottomWidth: 1,
  },
  todayCaption: {flex: 1, marginTop: 0, marginBottom: 0, borderBottomWidth: 0, paddingBottom: 0},
  todayMetrics: {marginTop: 12},
  dialogAction: {...typeScale.labelLarge, paddingHorizontal: spacing.m, paddingVertical: 14},
  dialogParagraph: {...typeScale.bodyMedium, marginBottom: spacing.m},
  notice: {...typeScale.micro, marginTop: spacing.m, marginBottom: spacing.xs},
  // The page's own footnote: the design's 11 dp muted line, one spacing step under the last row.
  caveat: {...typeScale.micro, marginTop: spacing.m},
  outboxRow: {flexDirection: "row", alignItems: "center", justifyContent: "space-between", gap: spacing.m},
  outboxText: {flexShrink: 1},
  // The skeleton is the shared row's own geometry: 48 dp holder, 12 dp gap, one 1 dp divider.
  row: {
    flexDirection: "row",
    alignItems: "center",
    gap: spacing.m,
    paddingVertical: spacing.m,
    borderBottomWidth: 1,
    width: "100%",
  },
  holder: {width: 48, height: 48, borderRadius: 12, flexShrink: 0},
  skeletonMain: {flex: 1, minWidth: 0, gap: spacing.s},
  skeletonTitle: {width: "58%", height: 15, borderRadius: 5},
  skeletonSubline: {width: "82%", height: 12, borderRadius: 5},
  skeletonCount: {width: 24, height: 23, borderRadius: 5},
});
