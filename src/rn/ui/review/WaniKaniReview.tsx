/**
 * Gaten
 * Copyright (C) 2026 Anurag Raut
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

/**
 * One WaniKani review in progress: the subject, the part of it being asked, and the field the answer
 * goes into.
 *
 * The screen is the queue's own shape. A subject asks for its meaning, and for its reading too when
 * WaniKani quizzes one — radicals and kana vocabulary are asked for their meaning alone, because
 * that is all WaniKani records for them. A part is finished when the right answer has been typed: a
 * wrong one is counted against that part, shows the answer in red, and asks for it to be typed before
 * the subject moves on, which is WaniKani's own rule; a right one shows in green and moves straight
 * on, as WaniKani's own flow does. That is why a wrong answer stops on its own card behind a Continue:
 * the button only clears the field for the retry, and the next check — not the button — finishes the
 * part. The review is submitted when every part of the subject is done, never when a field is typed.
 *
 * A radical that has no character is drawn from WaniKani's own image of it, fetched through the same
 * reference lookup the kanji pages use and cached on the device. That is the only way such a subject
 * can be asked about at all — its name is the answer, so the name cannot be the prompt.
 */
import React, {useEffect, useRef, useState} from "react";
import {
  ScrollView,
  StyleSheet,
  Text,
  TextInput,
  View,
  useWindowDimensions,
} from "react-native";
import {KeyboardAvoidingView} from "react-native-keyboard-controller";
import {useSafeAreaInsets} from "react-native-safe-area-context";
import {
  CONTENT_COLUMN,
  contentInsetFor,
  KANJI_LETTERING,
  spacing,
  typeScale,
} from "../tokens";
import {useTheme} from "../theme";
import {PressableScale} from "../PressableScale";
import {
  ActionFooter,
  AnswerInput,
  AnswerShake,
  BusyRow,
  Feedback,
  FilledAction,
  ProgressLine,
  SubHeader,
} from "./review-ui";
import {SubjectBadge, TaskLabel} from "./wanikani-card-ui";
import {RadicalDrawing} from "./WaniKaniRadical";
import {WANIKANI_FAILURE_LABELS} from "./wanikani-labels";
import {romajiToHiragana} from "./wanikani-romaji";
import {reviewCue} from "./wanikani-cue";
import {useJudgedAnswer} from "./useJudgedAnswer";
import {subjectProgress} from "./review-session";
import type {WaniKaniSession} from "./review-store";
import {AnswerRefusal, WaniKaniAnswerDetails} from "./WaniKaniAnswerDetails";

export function WaniKaniReview({
  session,
  busy,
  onBack,
  onEntry,
  onCheck,
  onContinue,
  onRetrySubmit,
  onToggleWrapUp,
}: {
  session: WaniKaniSession;
  busy: boolean;
  onBack: () => void;
  onEntry: (text: string) => void;
  onCheck: () => void;
  onContinue: () => void;
  onRetrySubmit: () => void;
  onToggleWrapUp: () => void;
}) {
  const {colors} = useTheme();
  const insets = useSafeAreaInsets();
  const [footerHeight, setFooterHeight] = useState(0);
  const {width} = useWindowDimensions();
  const contentInset = contentInsetFor(width);
  const item = session.items[session.index];
  const reading = session.part === "reading";
  const submitting = session.phase === "submitting";
  const reviewed = session.phase === "reviewed";
  const correct = session.phase === "correct";
  const failed = session.phase === "submitFailed";

  const inputRef = useRef<TextInput>(null);

  // Continue re-arms the same card; the field it cleared is the one the reader now needs.
  useEffect(() => {
    if (session.phase === "answering" && session.retrying) inputRef.current?.focus();
  }, [session.phase, session.retrying]);
  // The answer's own cue, fired on the judgement and not on the renders that follow it; the key it
  // returns is what the answer field's shake is pinned to. A refused reading is not a judgement, but
  // it earns the same shake and the same buzz: the tap did not go through.
  const shakeKey = useJudgedAnswer(reviewCue, session);

  if (item == null) return null;

  const characters = item.characters;
  // A single kanji gets the larger hero step; words use a wrapped display size that leaves room
  // for longer vocabulary on narrow screens.
  const single = characters != null && [...characters].length === 1;
  const {done, total} = subjectProgress(session.order, session.cursor);
  const progress = done / Math.max(1, total);
  // The typed answer wears the outcome: red on the wrong answer held for its retry, green on a
  // correct one while it is sent. The underline beneath it stays the action accent either way.
  const answerColor = reviewed
    ? colors.error
    : session.feedback?.tone === "right"
      ? colors.success
      : colors.onSurface;
  return (
    <View style={[styles.screen, {backgroundColor: colors.background, paddingTop: insets.top}]}>
      <KeyboardAvoidingView style={styles.screen} behavior="padding">
        <SubHeader
          title="WaniKani"
          right={`${Math.min(done + 1, total)} of ${total}`}
          action={
            <PressableScale
              accessibilityRole="button"
              accessibilityLabel={session.wrapUp ? "Resume the full session" : "Wrap up this session"}
              accessibilityState={{disabled: submitting || failed}}
              disabled={submitting || failed}
              onPress={onToggleWrapUp}
              style={styles.wrapUpAction}
            >
              <Text style={[styles.wrapUpLabel, {color: colors.accent, opacity: submitting || failed ? 0.4 : 1}]}>
                {session.wrapUp ? "Resume all" : "Wrap up"}
              </Text>
            </PressableScale>
          }
          onBack={onBack}
        />
        <View style={{paddingHorizontal: contentInset}}>
          <ProgressLine value={progress} height={3} />
        </View>
        {/* The footer sits under the keyboard while the reader types, so a save in flight is stated
            above the scrolling card instead: it stays on screen at any scroll position and the
            keyboard cannot cover it. The next prompt replaces it. */}
        {submitting && (
          <View style={[styles.pending, {paddingHorizontal: contentInset}]}>
            <BusyRow message="Saving to WaniKani" />
          </View>
        )}
        <ScrollView
          showsVerticalScrollIndicator={false}
          showsHorizontalScrollIndicator={false}
          style={styles.screen}
          contentContainerStyle={[styles.question, {paddingBottom: footerHeight + spacing.xl}]}
          keyboardShouldPersistTaps="handled"
        >
          <View style={[styles.reviewContent, {paddingHorizontal: contentInset}]}>
            <SubjectBadge type={item.type} level={item.level} />
            <View style={styles.hero}>
              {characters == null ? (
                <RadicalDrawing subjectId={item.subjectId} />
              ) : (
                <Text
                  numberOfLines={1}
                  adjustsFontSizeToFit
                  style={[
                    styles.prompt,
                    single ? styles.promptSingle : styles.promptWord,
                    {color: colors.onSurface},
                  ]}
                >
                  {characters}
                </Text>
              )}
              <View style={styles.taskPillWrap}>
                <TaskLabel task={reading ? "reading" : "meaning"} />
              </View>
            </View>
            <View style={styles.answerField}>
              {/* A judged answer holds the card with the answer in the field: the input stays editable
                  while it is held, while the retry a wrong one asks for is typed, and while the answer
                  is sent, and Enter continues from either stop instead of checking again. The submit
                  handler consumes the key's action without blurring, so focus — and the keyboard the
                  IME chooses to leave up — survive the judgement. */}
              <AnswerShake shakeKey={shakeKey}>
                {/* Drawn here, not as the input's native hint: once the text is erased Android places
                    the caret from the hint's layout and it lands at the right edge. With no hint the
                    empty field centres its caret like any other centred text. */}
                {session.entry === "" && (
                  <Text
                    pointerEvents="none"
                    accessible={false}
                    style={[styles.answerPlaceholder, {color: colors.onSurfaceVariant}]}
                  >
                    {reading ? "こたえ" : "Type the meaning"}
                  </Text>
                )}
                <AnswerInput
                  ref={inputRef}
                  key={`${session.index}:${session.part}`}
                  value={session.entry}
                  onChangeText={(text) => onEntry(reading ? romajiToHiragana(text) : text)}
                  editable={session.phase !== "submitFailed"}
                  autoFocus
                  autoCapitalize="none"
                  autoCorrect={false}
                  spellCheck={false}
                  returnKeyType="done"
                  submitBehavior="submit"
                  accessibilityLabel={reading ? "Reading answer" : "Meaning answer"}
                  style={{color: answerColor}}
                  onSubmitEditing={() => {
                    if (correct || reviewed) onContinue();
                    else if (session.phase === "answering" && session.entry.trim() !== "") onCheck();
                  }}
                />
              </AnswerShake>
            </View>
            {session.entryRefused && <AnswerRefusal text={session.refusalText} />}
            {session.feedback != null && (
              <Feedback centered tone={session.feedback.tone} text={session.feedback.text} />
            )}
            {/* Keyed by the prompt, so a new part or subject starts with the answer hidden. */}
            {session.feedback != null && (
              <WaniKaniAnswerDetails
                key={`${session.index}:${session.part}`}
                item={item}
                part={session.part}
              />
            )}
            {failed && (
              <Text accessibilityLiveRegion="polite" style={[styles.failure, {color: colors.error}]}>
                {session.authRejected
                  ? "WaniKani refused the saved token, so this review was not saved. Reconnect and start the queue again."
                  : `This review was not saved: ${
                      session.failure == null ? "WaniKani could not be reached" : WANIKANI_FAILURE_LABELS[session.failure]
                    }. Sending it again is safe — WaniKani records a review once.`}
              </Text>
            )}
          </View>
        </ScrollView>
      </KeyboardAvoidingView>
      {/* Keep the action beneath the keyboard; its Done key submits the answer. */}
      <ActionFooter bottomInset={insets.bottom} onHeightChange={setFooterHeight}>
        {failed ? (
          <FilledAction
            label={session.authRejected ? "Reconnect" : "Send again"}
            disabled={busy}
            onPress={session.authRejected ? onBack : onRetrySubmit}
          />
        ) : reviewed || correct ? (
          <FilledAction label="Continue" onPress={onContinue} />
        ) : (
          <FilledAction
            label="Check answer"
            disabled={busy || submitting || session.entry.trim() === ""}
            onPress={onCheck}
          />
        )}
      </ActionFooter>
    </View>
  );
}

/** Lettering of the card's big hero character. */
const HERO_LETTERING = KANJI_LETTERING;

const styles = StyleSheet.create({
  screen: {flex: 1},
  question: {
    flexGrow: 1,
    paddingTop: spacing.xl,
    paddingBottom: spacing.xl,
  },
  reviewContent: CONTENT_COLUMN,
  hero: {alignItems: "center", marginTop: spacing.m, marginBottom: spacing.m},
  prompt: {textAlign: "center", marginTop: spacing.m, width: "100%"},
  wrapUpAction: {minHeight: 44, justifyContent: "center", paddingHorizontal: spacing.m},
  wrapUpLabel: {...typeScale.labelMedium},
  promptSingle: {...typeScale.glyphHero, ...HERO_LETTERING},
  promptWord: {...typeScale.displayMedium, ...HERO_LETTERING},
  taskPillWrap: {marginTop: spacing.m},
  answerField: {position: "relative", width: "100%", marginTop: spacing.s},
  answerPlaceholder: {
    ...typeScale.headline,
    letterSpacing: 0,
    position: "absolute",
    left: 0,
    right: 0,
    top: 0,
    bottom: 0,
    textAlign: "center",
    textAlignVertical: "center",
  },
  failure: {...typeScale.bodySmall, marginTop: spacing.m, textAlign: "center"},
  pending: {marginTop: spacing.m},
});
