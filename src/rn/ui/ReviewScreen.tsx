/**
 * Saten
 * Copyright (C) 2026 Anurag Raut
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

/**
 * The review flow's page: AnkiDroid's deck list and card session, and WaniKani's connection and
 * review — one step at a time, all of them on this page's own ground.
 *
 * The page is pushed from Home's two service cards, and the step it draws is the review store's own
 * state, decided before the push. Back is the page's pop, which is the whole of leaving a step; there
 * is no landing page underneath it to come back to.
 *
 * Anki is AnkiDroid's own: the queue, the intervals on the rating buttons and the answer itself all
 * come from its content provider, and Saten keeps no progress of its own. The RN port of
 * AnkiReviewScreen.kt; the session's state lives in review-store, outside any component, so leaving
 * the page mid-session keeps the card, its timer and its open WaniKani details.
 *
 * The flow is AnkiDroid's: pick a deck (the deck Saten exports to first, if it is there), see the
 * question, reveal the answer, rate it once. Each rating is sent once and only once; the next card
 * always comes from a fresh query. WaniKani rides on the answer side only, from the note's own raw
 * fields — the card the reader is being graded on cannot leak its answer through a kanji page.
 *
 * The card is drawn as AnkiDroid rendered it, inside the workflow's own chrome: the design's compact
 * header, its thin progress line and its pinned actions. The prototype's centred question is a
 * mockup of a five-word card, and the card's own template decides where its text goes — what the
 * chrome fixes is where the deck's name, the reader's place and the one action they have live.
 *
 * Saten's own sentence cards are the exception: they are drawn from the note's fields, because
 * AnkiDroid's answer-only HTML leaves out the question side, which is where the sentence lives.
 */
import React, {useCallback, useEffect, useMemo, useRef, useState, type ReactNode} from "react";
import {
  Animated,
  BackHandler,
  Easing,
  Pressable,
  ScrollView,
  StyleSheet,
  Text,
  View,
  useWindowDimensions,
  type StyleProp,
  type ViewStyle,
} from "react-native";
import {useIsFocused} from "@react-navigation/native";
import {useSafeAreaInsets} from "react-native-safe-area-context";
import {Collapsible, DisclosureChevron} from "./Collapsible";
import * as Anki from "../native/SatenAnki";
import {downloadAnkiDroid} from "./anki/anki-actions";
import * as SatenWaniKani from "../native/SatenWaniKani";
import * as SatenHaptics from "../native/SatenHaptics";
import {lookupFurigana, type FuriganaSpan} from "../native/SatenDict";
import {SatenCardWebView} from "../native/SatenCardWebView";
import {Button, distinctIdeographs, Icon} from "./components";
import {PressableScale} from "./PressableScale";
import {CONTENT_COLUMN, MAX_CONTENT_WIDTH, contentInsetFor, shape, spacing, typeScale} from "./tokens";
import {useTheme, type Theme} from "./theme";
import {OutlinedButton} from "./settings/settings-components";
import {DialogShell} from "./DialogShell";
import {ScreenHeader} from "./ScreenHeader";
import {
  ProviderSetupDialog,
  ProviderSetupHelpTrigger,
} from "./review/provider-setup-help";
import {WaniKaniPanel} from "./wanikani/WaniKaniPanel";
import {RtkKanjiPanel} from "./rtk/RtkKanjiPanel";
import {KanjiPillList, VocabularyPillList} from "./reference/KanjiPillList";
import {MeaningSection} from "./reference/ReferenceSenses";
import {
  ExampleSentencesBody,
  ReferenceExampleList,
  useExampleSentences,
} from "./reference/ReferenceExamples";
import {splitAnkiSenses} from "./reference/anki-senses";
import {senseLines} from "./search/meaningList";
import {kanjiReferenceLabel, showKanjiStrip, useKanjiReferenceSource} from "./kanjiReference";
import {useWaniKaniVocabulary} from "./wanikani/useWaniKaniVocabulary";
import {
  ankiSessionProgress,
  shouldConfirmLeaving,
  stepDepth,
  type ConfirmableStep,
  type ReviewFailure,
  type ReviewStep,
} from "./review/review-store";
import {reviewActions, useReview} from "./review/useReview";
import {ratingSoundFor} from "./review/rating-sound";
import {cardDocument, frontTypography, sentenceImageDocument} from "./review/card-document";
import {
  headwordRuns,
  isRubyNode,
  layoutSentenceLines,
  layoutSentenceLinesWithFurigana,
  mergeSentenceFurigana,
  sentenceTypographyHtml,
  type SentenceCard,
  type SentencePiece,
} from "./review/sentence-card";
import {atTeachStart} from "./review/wanikani-lesson-steps";
import {DetailsReveal} from "./review/DetailsReveal";
import {AnkiDeckPicker} from "./review/AnkiDeckPicker";
import {WaniKaniConnect} from "./review/WaniKaniConnect";
import {WaniKaniHome} from "./review/WaniKaniHome";
import {WaniKaniLesson} from "./review/WaniKaniLesson";
import {WaniKaniReview} from "./review/WaniKaniReview";
import {
  ActionFooter,
  BusyRow,
  FilledAction,
  ProgressLine,
  RatingBar,
  StateBlock,
  StepEnter,
  SubHeader,
} from "./review/review-ui";
import {OverflowMenu} from "./OverflowMenu";
import type {WaniKaniFailure} from "../native/SatenWaniKani";

/** How long a rating's answer flash lasts: half fading in, half fading out. */
const FLASH_MS = 250;

/** How opaque that tint gets: enough to read as an answer, not enough to hide the word under it. */
const FLASH_ALPHA = 0.18;

/** The curve a press — and the flash's half-sweep — answers with. */
const FLASH_EASING = Easing.bezier(0.4, 0, 0.2, 1);

/** The line for an AnkiDroid failure, without any of the provider's internals. */
function failureMessage(failure: ReviewFailure, detail?: string): string {
  if (failure === "PROVIDER" && detail != null) {
    return `Anki could not do that: ${detail}`;
  }
  switch (failure) {
    case "NOT_INSTALLED":
      return "Install Anki and finish setup, then return to review.";
    case "PERMISSION":
      return "Allow Saten to read and answer Anki cards.";
    case "NOT_SET_UP":
      return "Finish setup in Anki, then return to review.";
    case "NOT_FOUND":
      return "That card is no longer in Anki.";
    case "MALFORMED":
      return "Saten couldn't read Anki's response.";
    default:
      return "Anki couldn't complete the request.";
  }
}

/** Why a WaniKani read failed, in the same words the rest of the app uses for it. */
const WANIKANI_FAILURE_LABELS: Record<WaniKaniFailure, string> = {
  OFFLINE: "Saten could not reach WaniKani",
  TIMEOUT: "the request timed out",
  RATE_LIMITED: "WaniKani is limiting requests just now",
  SERVER: "WaniKani reported a server error",
  TOO_LARGE: "the answer was too large to keep",
  MALFORMED: "WaniKani sent something Saten could not read",
  STORAGE: "this device could not save the answer",
};

/** Opens AnkiDroid itself, for the media or the session this screen cannot show. */
function openAnkiDroid() {
  void Anki.openAnkiDroid().catch(() => {});
}

/**
 * The body of one of the page's own states: centred in the display it owns outright. The page is
 * pushed, so the shell's floating bar is not under it and nothing has to be reserved for it.
 */
function stateBody(bottomInset: number, contentInset: number): StyleProp<ViewStyle> {
  return [
    styles.centred,
    {
      paddingHorizontal: contentInset,
      paddingBottom: bottomInset + spacing.l,
    },
  ];
}

/**
 * The one question leaving work in progress asks, in the reader's own words: what leaving does not
 * send or grade, and where the reader ends up. Only the steps `shouldConfirmLeaving` names have an
 * answer here; the reader's place is kept in every case, because both services' sessions stay in the
 * store and their hubs offer them back.
 */
function leaveQuestion(step: ConfirmableStep): {title: string; body: string} {
  switch (step.kind) {
    case "session":
      return {
        title: "Leave the review session?",
        body:
          "Ratings you have given are sent to Anki. The card you are on stays unanswered, and you " +
          "go back to the deck list.",
      };
    case "wkReview":
      return {
        title: "Leave the review session?",
        body:
          "Nothing is sent to WaniKani by leaving. The subject you are on stays unanswered and " +
          "your place in the queue is kept, so you can pick the review up again.",
      };
    case "wkLesson":
      return {
        title: "Leave the lesson?",
        body:
          "Nothing is sent to WaniKani by leaving. The subjects you have not finished stay in " +
          "your lessons, and the ones already started stay started.",
      };
  }
}

/**
 * The review flow's page, as the shell mounts it. `onExit` is the pop that leaves it.
 *
 * The setup help's dialog is held here rather than inside the screen it stands over: the reader
 * leaves Saten to install or set up AnkiDroid, and the screen behind the help is re-read and
 * replaced on the way back. Held here, the dialog and the block the reader was reading stay put.
 */
export function ReviewScreen({
  onExit,
  onOpenSettingsPage,
}: {
  onExit: () => void;
  /**
   * The shell's own way to a settings page on this stack: an open reference page hands the reader
   * to WaniKani's settings to connect a token, and Back returns to the card they were on.
   */
  onOpenSettingsPage?: (page: "wanikani") => void;
}) {
  const theme = useTheme();
  const {colors} = theme;
  // A settings page this page opened: WaniKani's, whose Get a token hands the reader to the browser.
  // While it is over this page the card must not move (see `useReview`); it is cleared the moment
  // the reader is back here.
  const [settingsDetour, setSettingsDetour] = useState(false);
  const review = useReview(settingsDetour);
  const isFocused = useIsFocused();
  const [confirmLeave, setConfirmLeave] = useState(false);
  const [ankiHelpOpen, setAnkiHelpOpen] = useState(false);
  const step = review.step;
  const ankiHelp = (
    <ProviderSetupHelpTrigger provider="anki" onPress={() => setAnkiHelpOpen(true)} />
  );

  /**
   * The reader can connect WaniKani from the settings page this screen opens over itself. Coming
   * back re-reads any open reference page once, so the token it now has shows; the review store is
   * never touched, so the card being answered stays exactly as it was left — unanswered and
   * ungraded. A changed key is the panel's own cue to look again; the overlay caller, which has no
   * navigator, never sets one.
   */
  const [referenceReload, setReferenceReload] = useState(0);
  const wasFocused = useRef(isFocused);
  useEffect(() => {
    if (isFocused && !wasFocused.current) {
      // Back here: the detour is over, and both the detour and the open reference look again.
      setSettingsDetour(false);
      setReferenceReload((count) => count + 1);
    }
    wasFocused.current = isFocused;
  }, [isFocused]);

  /**
   * The page's own route into WaniKani's settings, marking the detour on the way: the settings
   * page's Get a token leaves Saten for the browser, and the card must not move while the reader is
   * away — nor may the reference they tapped Connect from close under them.
   */
  const openWaniKaniSettings =
    onOpenSettingsPage == null
      ? undefined
      : () => {
          setSettingsDetour(true);
          onOpenSettingsPage("wanikani");
        };

  /**
   * Back from this screen. Work in progress asks first — the Anki card, the WaniKani review and the
   * lesson batch alike — and confirming is one step back: an Anki session goes to the deck list, as
   * does a card that failed, because leaving a session is not leaving the deck; a WaniKani review or
   * lesson is the page's own pop, which is where Back already went. Every other step is the page's own
   * pop — the deck list, WaniKani's connection screen and its queue were all opened from Home, and Back
   * returns there. Nothing unsent is lost by any of it: Anki grades only what was rated, a WaniKani
   * review is sent when a subject is finished, and either service's session is kept with its place.
   */
  const leave = useCallback(() => {
    if (review.busy) return;
    if (shouldConfirmLeaving(review.step)) {
      setConfirmLeave(true);
      return;
    }
    switch (review.step.kind) {
      case "done":
        reviewActions.changeDeck();
        return;
      case "failed":
        if (review.deck != null) {
          reviewActions.changeDeck();
          return;
        }
        onExit();
        return;
      default:
        onExit();
    }
  }, [review.busy, review.step.kind, review.deck, onExit]);

  /**
   * The hardware key's route out, shared with the teaching phase: a lesson steps back one step at a
   * time until the very first one, where there is nothing left to step into and Back leaves instead.
   * Every other step is `leave`'s own business — the question for work in progress included.
   */
  const hardwareBack = useCallback(() => {
    const current = review.step;
    if (
      current.kind === "wkLesson" &&
      current.session.phase === "teaching" &&
      !atTeachStart(current.session)
    ) {
      reviewActions.lessonBack();
      return;
    }
    leave();
  }, [review.step, leave]);

  // Back is guarded only where leaving is a decision: work in progress that asks first, or a failure
  // that belongs to a deck the reader is still in. Every other step is the page's own pop, which the
  // stack already performs — a handler there would only take the platform's Back away and hand it
  // straight back.
  useEffect(() => {
    if (!isFocused) return;
    const takesItsOwnBack =
      shouldConfirmLeaving(review.step) ||
      review.step.kind === "done" ||
      (review.step.kind === "failed" && review.deck != null);
    if (!takesItsOwnBack) return;
    const subscription = BackHandler.addEventListener("hardwareBackPress", () => {
      hardwareBack();
      return true;
    });
    return () => subscription.remove();
  }, [isFocused, review.step.kind, review.deck, hardwareBack]);

  // The question belongs to the step that raised it: a session that is sent, or a batch that finishes,
  // while the question is up takes it down with it rather than leaving a modal over the screen that
  // replaced it — and never lets it reappear over the next one the reader starts.
  useEffect(() => {
    setConfirmLeave(false);
  }, [step.kind]);

  const question = shouldConfirmLeaving(step) ? leaveQuestion(step) : null;
  /** Confirmed: one step back from the work the question was about. */
  const leaveConfirmed = useCallback(() => {
    setConfirmLeave(false);
    // Back to the deck list, not out of the review flow: the reader still has decks to review, and
    // the card they walked away from is not theirs to grade.
    if (review.step.kind === "session") reviewActions.changeDeck();
    else onExit();
  }, [review.step.kind, onExit]);

  const requestAnkiPermission = useCallback(() => {
    void Anki.requestPermission()
      .then((granted) => {
        if (granted) reviewActions.openAnki();
        else reviewActions.permissionDenied();
      })
      .catch(() => reviewActions.permissionDenied());
  }, []);

  // The side a screen arrives from: deeper than the step before it means it was opened from here,
  // and a move back enters from the leading edge.
  const depth = stepDepth(step);
  const lastDepth = useRef(depth);
  const forward = depth >= lastDepth.current;
  useEffect(() => {
    lastDepth.current = depth;
  }, [depth]);

  return (
    <View style={[styles.screen, {backgroundColor: colors.background}]}>
      <StepEnter pageKey={step.kind} forward={forward}>
        {step.kind === "opening" ? (
          step.source === "anki" ? (
            <AnkiDeckPicker help={ankiHelp} decks={[]} busy onBack={onExit} onStart={() => {}} />
          ) : <OpeningView source={step.source} onBack={onExit} />
        ) : step.kind === "blocked" ? (
          <BlockedView
            theme={theme}
            failure={step.failure}
            busy={review.busy}
            help={ankiHelp}
            onBack={leave}
            onGrant={requestAnkiPermission}
          />
        ) : step.kind === "decks" ? (
          <AnkiDeckPicker
            help={ankiHelp}
            decks={step.decks}
            filteredEmpty={step.filteredEmpty}
            busy={review.busy}
            onBack={leave}
            onStart={(deck) => reviewActions.startDeck(deck)}
          />
        ) : step.kind === "session" ? (
          <AnkiSession
            theme={theme}
            session={step}
            busy={review.busy}
            expandedVocabulary={review.expandedVocabulary}
            expandedKanji={review.expandedKanji}
            expandedRadical={review.expandedRadical}
            canUndo={review.canUndo}
            undoing={review.undoing}
            onUndo={() => reviewActions.undo()}
            onCardAction={(action) => reviewActions.cardAction(step, action)}
            onBack={leave}
            onReveal={() => reviewActions.reveal()}
            onGrade={(ease) => reviewActions.grade(step, ease)}
            onVocabulary={(word) => reviewActions.toggleVocabulary(word)}
            onKanji={(character) => reviewActions.toggleKanji(character)}
            onRadical={(id) => reviewActions.toggleRadical(id)}
            onCloseDetails={() => reviewActions.closeDetails()}
            onOpenSettings={openWaniKaniSettings}
            referenceReload={referenceReload}
          />
        ) : step.kind === "wkConnect" ? (
          <WaniKaniConnect
            rejected={step.rejected}
            busy={review.busy}
            onBack={leave}
            onConnect={(token) => reviewActions.connectWaniKani(token)}
          />
        ) : step.kind === "wkHome" ? (
          <WaniKaniHome
            hub={step}
            busy={review.busy}
            onBack={leave}
            onStartReviews={() => reviewActions.startReviews()}
            onStartLessons={() => reviewActions.startLessons()}
            onRetrySync={() => reviewActions.retryWaniKaniSync()}
            onConnect={() => reviewActions.showWaniKaniConnect()}
            onSendWaiting={() => reviewActions.wkSendWaiting()}
            onClearRejected={() => reviewActions.wkClearRejected()}
          />
        ) : step.kind === "wkReview" ? (
          <WaniKaniReview
            session={step.session}
            busy={review.busy}
            onBack={leave}
            onEntry={(text) => reviewActions.wkEntry(text)}
            onCheck={() => reviewActions.wkCheck()}
            onContinue={() => reviewActions.wkContinue()}
            onRetrySubmit={() => reviewActions.wkRetrySubmit()}
            onToggleWrapUp={() => reviewActions.wkToggleWrapUp()}
          />
        ) : step.kind === "wkLesson" ? (
          <WaniKaniLesson
            session={step.session}
            busy={review.busy}
            onBack={leave}
            onStepBack={() => reviewActions.lessonBack()}
            onNext={() => reviewActions.lessonNext()}
            onEntry={(text) => reviewActions.lessonEntry(text)}
            onCheck={() => reviewActions.lessonCheck()}
            onContinue={() => reviewActions.lessonContinue()}
            onRetrySubmit={() => reviewActions.lessonRetrySubmit()}
          />
        ) : step.kind === "wkFailed" ? (
          <WaniKaniFailedView
            theme={theme}
            step={step}
            busy={review.busy}
            onBack={leave}
            onRetry={() => reviewActions.retryWaniKani()}
          />
        ) : step.kind === "done" ? (
          <DoneView
          theme={theme}
          deckName={step.deckName}
          busy={review.busy}
          canUndo={review.canUndo}
          onUndo={() => reviewActions.undo()}
          onFinish={leave}
        />
        ) : (
          <FailedView
            theme={theme}
            step={step}
            busy={review.busy}
            onBack={leave}
            onRetry={() => reviewActions.retry()}
            onChangeDeck={() => reviewActions.changeDeck()}
          />
        )}
      </StepEnter>

      {/* Above the step the page is drawing: the reader goes to AnkiDroid's own screens from here,
          and what comes back may be a different step of the flow. */}
      <ProviderSetupDialog
        provider="anki"
        open={ankiHelpOpen}
        onDismiss={() => setAnkiHelpOpen(false)}
      />

      {/* Work in progress is on screen, so leaving is worth one question — never a grade, never a
          discard, and never a question about a step that has already finished. */}
      {confirmLeave && question != null && (
        <DialogShell
          title={question.title}
          onDismiss={() => setConfirmLeave(false)}
          actions={
            <>
              <TextAction
                theme={theme}
                label="Stay"
                onPress={() => setConfirmLeave(false)}
              />
              <TextAction theme={theme} label="Leave" onPress={leaveConfirmed} />
            </>
          }
        >
          <Text style={[typeScale.bodyMedium, {color: colors.onSurface}]}>{question.body}</Text>
        </DialogShell>
      )}
    </View>
  );
}

/** One text-only action, for the moves beside a surface's main one. */
function TextAction({
  theme,
  label,
  onPress,
}: {
  theme: Theme;
  label: string;
  onPress: () => void;
}) {
  return (
    <PressableScale
      accessibilityRole="button"
      accessibilityLabel={label}
      onPress={onPress}
      style={styles.textAction}
    >
      <Text style={[typeScale.labelLarge, {color: theme.colors.accent}]}>{label}</Text>
    </PressableScale>
  );
}

/**
 * The read that precedes a step: the page is pushed before AnkiDroid's status or WaniKani's token has
 * answered, so it says what is being opened rather than drawing whatever step the reader left behind.
 */
function OpeningView({
  source,
  onBack,
}: {
  source: "anki" | "waniKani";
  onBack: () => void;
}) {
  const {colors} = useTheme();
  const insets = useSafeAreaInsets();
  const {width} = useWindowDimensions();
  const contentInset = contentInsetFor(width);
  return (
    <View style={[styles.screen, {backgroundColor: colors.background, paddingTop: insets.top}]}>
      <SubHeader title={source === "anki" ? "Anki" : "WaniKani"} onBack={onBack} />
      <View
        style={[
          styles.centred,
          {paddingHorizontal: contentInset, paddingBottom: insets.bottom + spacing.l},
        ]}
      >
        <BusyRow
          message={source === "anki" ? "Opening Anki" : "Reading WaniKani"}
        />
      </View>
    </View>
  );
}

/** Review cannot run at all: what is missing, and the one thing that fixes it. */
function BlockedView({
  theme,
  failure,
  busy,
  help,
  onBack,
  onGrant,
}: {
  theme: Theme;
  failure: ReviewFailure;
  busy: boolean;
  /** The setup help's trigger, owned by the page so its dialog outlives this screen. */
  help: React.ReactNode;
  onBack: () => void;
  onGrant: () => void;
}) {
  const {colors} = theme;
  const insets = useSafeAreaInsets();
  const {width} = useWindowDimensions();
  const contentInset = contentInsetFor(width);
  const title =
    failure === "NOT_INSTALLED"
      ? "Anki is not installed"
      : failure === "NOT_SET_UP"
        ? "Anki setup needed"
        : failure === "PERMISSION"
          ? "Anki access needed"
          : "Review unavailable";
  return (
    <View style={[styles.screen, {backgroundColor: colors.background, paddingTop: insets.top}]}>
      {/* The setup help stands on the blocked screen too: the reader who has not set AnkiDroid up is
          the one who needs the steps, and it is reachable whatever the failure is. */}
      <ScreenHeader title="Anki" onBack={onBack} trailing={help} />
      <ScrollView
        showsVerticalScrollIndicator={false}
        showsHorizontalScrollIndicator={false}
        style={styles.screen}
        contentContainerStyle={stateBody(insets.bottom, contentInset)}
      >
        <StateBlock
          mark={<Icon name={failure === "PERMISSION" ? "key" : "error"} size={30} color={colors.onSurfaceVariant} />}
          title={title}
          body={failureMessage(failure)}
        >
          {failure === "NOT_INSTALLED" && (
            <FilledAction label="Download Anki" onPress={downloadAnkiDroid} />
          )}
          {failure === "PERMISSION" && (
            <FilledAction label="Allow access" disabled={busy} onPress={onGrant} />
          )}
          {failure === "NOT_SET_UP" && (
            <OutlinedButton label="Open Anki" onPress={openAnkiDroid} />
          )}
        </StateBlock>
      </ScrollView>
    </View>
  );
}

/** One card: its rendered HTML (or, for a Saten sentence card, its sentence and image), the kanji
 *  section under it, and the actions pinned at the bottom. WaniKani opens in place: a kanji expands
 *  its details as a page of its own, and a radical inside opens one level deeper. */
function AnkiSession({
  theme,
  session,
  busy,
  expandedVocabulary,
  expandedKanji,
  expandedRadical,
  canUndo,
  undoing,
  onUndo,
  onCardAction,
  onBack,
  onReveal,
  onGrade,
  onVocabulary,
  onKanji,
  onRadical,
  onCloseDetails,
  onOpenSettings,
  referenceReload,
}: {
  theme: Theme;
  session: Extract<ReviewStep, {kind: "session"}>;
  busy: boolean;
  expandedVocabulary: string | null;
  expandedKanji: string | null;
  expandedRadical: number | null;
  /** Whether a rating is still held on the device, and so can be taken back. */
  canUndo: boolean;
  /** An undo is in flight, so busy is not a rating being saved. */
  undoing: boolean;
  onUndo: () => void;
  /** Bury, suspend or delete the card on screen. */
  onCardAction: (action: Anki.CardAction) => void;
  onBack: () => void;
  onReveal: () => void;
  onGrade: (ease: number) => void;
  onVocabulary: (word: string) => void;
  onKanji: (character: string) => void;
  onRadical: (id: number) => void;
  onCloseDetails: () => void;
  /** The panels' connect action: this page's own route to WaniKani's settings, detour marked. */
  onOpenSettings?: () => void;
  /** Bumped when the reader returns to this page, so an open reference page looks again. */
  referenceReload: number;
}) {
  const {colors} = theme;
  const insets = useSafeAreaInsets();
  const [footerHeight, setFooterHeight] = useState(0);
  const {width} = useWindowDimensions();
  const contentInset = contentInsetFor(width);
  const cardWidth = Math.min(width, MAX_CONTENT_WIDTH) - spacing.m * 2;
  const sentenceCardWidth = Math.min(width, MAX_CONTENT_WIDTH) - contentInset * 2;
  const card = session.card;
  const sentenceCard = card.sentenceCard;
  const isSentenceCard = sentenceCard != null;
  const sentenceImage = sentenceCard?.image ?? null;
  const kanjiReference = useKanjiReferenceSource();
  const [cachedMediaToken, setCachedMediaToken] = useState<number | null>(null);
  const [sentenceImageState, setSentenceImageState] = useState<{token: number; cached: boolean} | null>(null);
  useEffect(() => {
    if (session.mediaFiles.length === 0) return;
    let cancelled = false;
    void Anki.hasAllCachedMedia(session.mediaFiles)
      .then((cached) => {
        if (!cancelled) setCachedMediaToken(cached ? session.token : null);
      })
      .catch(() => {});
    return () => {
      cancelled = true;
    };
  }, [session.token, session.mediaFiles]);
  useEffect(() => {
    if (sentenceImage == null) return;
    let cancelled = false;
    void Anki.hasAllCachedMedia([sentenceImage])
      .then((cached) => {
        if (!cancelled) setSentenceImageState({token: session.token, cached});
      })
      .catch(() => {
        if (!cancelled) setSentenceImageState({token: session.token, cached: false});
      });
    return () => {
      cancelled = true;
    };
  }, [session.token, sentenceImage]);
  const sentenceImageCached =
    sentenceImage != null &&
    sentenceImageState?.token === session.token &&
    sentenceImageState.cached;
  const drawsOwnMedia = isSentenceCard
    ? sentenceImage != null && session.mediaFiles.every((file) => file === sentenceImage)
    : !(session.revealed && card.answerFields != null);
  const showMediaNote = isSentenceCard
    ? session.mediaFiles.length > 0
      ? !(drawsOwnMedia && sentenceImageCached)
      : sentenceImage != null &&
        sentenceImageState?.token === session.token &&
        !sentenceImageState.cached
    : session.mediaFiles.length > 0 && !(drawsOwnMedia && cachedMediaToken === session.token);

  // The corpus is the example source; the note's own sentence is the fallback for a word the
  // corpus does not carry. A sentence card already shows its sentence, so it has no fallback. Both
  // are on the device, so the answer never waits on a network.
  const storedSentence = session.revealed && !isSentenceCard ? card.exampleSentence : null;
  const exampleTerm = session.revealed
    ? sentenceCard != null
      ? displayAnkiField(sentenceCard.expression)
      : card.answerFields != null
        ? card.answerFields.expression.trim()
        : null
    : null;
  const [expandedExamples, setExpandedExamples] = useState<{token: number; expanded: boolean} | null>(null);
  const examplesExpanded = expandedExamples?.token === session.token && expandedExamples.expanded;
  const showExamples =
    session.revealed && ((exampleTerm != null && exampleTerm !== "") || storedSentence != null);

  // The kanji of the word, in first-occurrence order: from the expression when the note's schema is
  // known, and from every field of an arbitrary template. The pills are drawn after the reveal only,
  // so a tap can never reveal part of the answer.
  const kanji = useMemo(
    () => distinctIdeographs(card.kanjiSource),
    [card.kanjiSource]
  );
  // WaniKani's pills only have somewhere to go while a token is stored; read again on each card and
  // when the reader comes back to this page, which covers connecting in Settings.
  const [wanikaniConfigured, setWanikaniConfigured] = useState(false);
  useEffect(() => {
    let cancelled = false;
    void SatenWaniKani.isConfigured().then((configured) => {
      if (!cancelled) setWanikaniConfigured(configured);
    });
    return () => {
      cancelled = true;
    };
  }, [session.token, referenceReload]);

  const kanjiAllowed = showKanjiStrip(kanjiReference, wanikaniConfigured);
  // The vocabulary pill above the kanji is drawn only for WaniKani with a token; RTK has none.
  const vocabulary = useWaniKaniVocabulary(
    session.revealed ? exampleTerm : null,
    referenceReload,
  );
  // Keep the headword available when the reader looks up another kanji in the sentence.
  const kanjiCharacters =
    isSentenceCard && expandedKanji != null && !kanji.includes(expandedKanji)
      ? [...kanji, expandedKanji]
      : kanji;
  const vocabularyCharacters = vocabulary?.characters ?? null;
  const showKanjiSection =
    session.revealed &&
    ((kanjiAllowed && kanjiCharacters.length > 0) || vocabularyCharacters != null);

  // The rating just sent, from the card it was sent for on: a new card starts with nothing
  // flashing, and the sweep is half FLASH_MS fading in and half fading out.
  const [flashTint, setFlashTint] = useState<string | null>(null);
  const [flashColor, setFlashColor] = useState<string | null>(null);
  const flashAlpha = useRef(new Animated.Value(0)).current;

  // A new card starts with nothing flashing.
  useEffect(() => {
    setFlashTint(null);
    setFlashColor(null);
    flashAlpha.setValue(0);
  }, [session.token, flashAlpha]);

  useEffect(() => {
    if (flashTint == null) {
      Animated.timing(flashAlpha, {
        toValue: 0,
        duration: FLASH_MS / 2,
        easing: FLASH_EASING,
        useNativeDriver: true,
      }).start();
      return;
    }
    setFlashColor(flashTint);
    Animated.timing(flashAlpha, {
      toValue: FLASH_ALPHA,
      duration: FLASH_MS / 2,
      easing: FLASH_EASING,
      useNativeDriver: true,
    }).start(({finished}) => {
      if (finished) setFlashTint(null);
    });
  }, [flashTint, flashAlpha]);

  const scrollRef = useRef<ScrollView>(null);
  const scrollY = useRef(0);
  const stripY = useRef(0);
  const wasDetailsOpen = useRef<boolean | null>(null);
  const lastScrolledKanji = useRef<string | null>(null);

  useEffect(() => {
    stripY.current = 0;
    wasDetailsOpen.current = null;
    lastScrolledKanji.current = null;
  }, [session.token]);

  // Opening brings the details into view; closing simply settles. On a word card this is keyed on
  // *whether* details are open, so switching pills leaves the surface where it is. A sentence card's
  // kanji are tapped up in the sentence, away from the details, so every new page scrolls to them.
  const detailsOpen = expandedVocabulary != null || expandedKanji != null;
  const detailKey =
    expandedVocabulary != null
      ? `vocabulary:${expandedVocabulary}`
      : expandedKanji != null
        ? `kanji:${expandedKanji}`
        : null;
  useEffect(() => {
    if (isSentenceCard) {
      if (detailKey == null || !showKanjiSection) {
        lastScrolledKanji.current = null;
        return;
      }
      if (lastScrolledKanji.current === detailKey) return;
      lastScrolledKanji.current = detailKey;
    } else {
      if (wasDetailsOpen.current === detailsOpen) return;
      wasDetailsOpen.current = detailsOpen;
      if (!detailsOpen) return;
    }
    // After the reveal (Collapsible's 220 ms), never during it: the page is still growing, and a
    // scroll clamped to the height it has right now would stop short of the details it was asked
    // to bring into view. The section lands 8dp below the deck space's top.
    const timer = setTimeout(() => {
      const targetY = Math.max(0, stripY.current - spacing.s);
      if (stripY.current > 0 && targetY > scrollY.current) {
        scrollRef.current?.scrollTo({y: targetY, animated: true});
      }
    }, 240);
    return () => clearTimeout(timer);
  }, [isSentenceCard, detailKey, detailsOpen, showKanjiSection]);

  // The card the delete question was asked about, so the next card never inherits it.
  const [deleteToken, setDeleteToken] = useState<number | null>(null);

  const progress = ankiSessionProgress(session.remaining, session.initialTotal);

  return (
    <View style={[styles.screen, {backgroundColor: colors.background, paddingTop: insets.top}]}>
      <SubHeader
        title={session.revealed ? "Answer" : card.deckName}
        right={progress.label}
        action={
          <OverflowMenu
            accessibilityLabel="Card options"
            items={[
              {icon: "undo", label: "Undo last rating", disabled: !canUndo || busy, onPress: onUndo},
              {
                icon: "schedule",
                label: "Bury card",
                detail: "Hide until tomorrow",
                disabled: busy,
                onPress: () => onCardAction("bury"),
              },
              {
                icon: "pause_circle",
                label: "Suspend card",
                detail: "Hide until unsuspended in Anki",
                disabled: busy,
                onPress: () => onCardAction("suspend"),
              },
              {
                icon: "delete",
                label: "Delete note",
                destructive: true,
                disabled: busy,
                onPress: () => setDeleteToken(session.token),
              },
            ]}
          />
        }
        onBack={onBack}
      />
      {progress.value != null && (
        <View style={{paddingHorizontal: contentInset}}>
          <ProgressLine value={progress.value} />
        </View>
      )}
      {/* The deck space is one surface: the card, its kanji strip and the inline details scroll
          together. A one-word question sits in the middle of the screen; a tall card scrolls. */}
      <ScrollView
        showsVerticalScrollIndicator={false}
        showsHorizontalScrollIndicator={false}
        ref={scrollRef}
        style={styles.screen}
        onScroll={(e) => {
          scrollY.current = e.nativeEvent.contentOffset.y;
        }}
        scrollEventThrottle={16}
        contentContainerStyle={[styles.deckSpace, {paddingBottom: footerHeight + spacing.xl}]}
      >
        <View
          style={[
            styles.deckContent,
            {paddingHorizontal: isSentenceCard || session.revealed ? contentInset : spacing.m},
          ]}
        >
        {/* The card, straight on the screen's background: the note's text is the content, and a
            surface of its own around it is a panel the reader has to read through. The box is only
            there for the flash to sit over. */}
        <View style={styles.cardBox}>
          {sentenceCard != null ? (
            <SentenceCardView
              key={session.token}
              theme={theme}
              card={sentenceCard}
              revealed={session.revealed}
              contentWidth={sentenceCardWidth}
              showImage={sentenceImageCached}
              kanjiInteractive={session.revealed && kanjiAllowed}
              selectedKanji={expandedKanji}
              onKanji={onKanji}
            />
          ) : session.revealed && card.answerFields != null ? (
            // Keyed per card so the next one starts with its meanings collapsed.
            <StructuredAnkiAnswer
              key={session.token}
              theme={theme}
              fields={card.answerFields}
              kanjiInteractive={kanjiAllowed}
              selectedKanji={expandedKanji}
              onKanji={onKanji}
            />
          ) : (
            <CardHtml
              theme={theme}
              card={card}
              revealed={session.revealed}
              contentWidth={cardWidth}
            />
          )}
          {/* The answer flash is drawn over the rendered card, never through it. */}
          {flashColor != null && (
            <Animated.View
              pointerEvents="none"
              style={[
                StyleSheet.absoluteFill,
                {backgroundColor: flashColor, opacity: flashAlpha},
              ]}
            />
          )}
        </View>

        {showExamples && (
          <ExampleSentences
            key={session.token}
            theme={theme}
            term={exampleTerm}
            storedSentence={storedSentence}
            expanded={Boolean(examplesExpanded)}
            onToggle={() => setExpandedExamples({token: session.token, expanded: !examplesExpanded})}
          />
        )}

        {showKanjiSection && (
          <View
            style={styles.waniKaniSection}
            onLayout={(e) => {
              stripY.current = e.nativeEvent.layout.y;
            }}
          >
            {vocabulary != null && (
              <View>
                <Text
                  accessibilityRole="header"
                  style={[typeScale.titleSmall, styles.waniKaniTitle, {color: colors.onSurface}]}
                >
                  WaniKani vocabulary
                </Text>
                <VocabularyPillList
                  word={vocabulary.characters}
                  meaning={vocabulary.primaryMeaning}
                  selected={expandedVocabulary === vocabulary.characters}
                  onSelect={onVocabulary}
                />
              </View>
            )}
            {kanjiAllowed && kanjiCharacters.length > 0 && (
              <View style={vocabulary != null ? styles.referenceGroupSpaced : undefined}>
                <Text
                  accessibilityRole="header"
                  style={[typeScale.titleSmall, styles.waniKaniTitle, {color: colors.onSurface}]}
                >
                  {kanjiReferenceLabel(kanjiReference)}
                </Text>
                <KanjiPillList characters={kanjiCharacters} selected={expandedKanji} onSelect={onKanji} />
              </View>
            )}
            {/* The details open by growing to their own height and closing by collapsing it, with
                the page inside fading in: the strip above is what was tapped, so nothing here
                moves sideways under it. */}
            <View style={styles.detailsTop}>
              <DetailsReveal open={detailsOpen} pageKey={detailKey ?? "none"}>
                {detailKey == null ? null : (
                  <View style={styles.detailsWidth}>
                    {expandedVocabulary != null ? (
                      <WaniKaniPanel
                        target={{kind: "vocabulary", word: expandedVocabulary}}
                        showBack={false}
                        scrollable={false}
                        compact={false}
                        embedded
                        onRadical={onRadical}
                        onSettings={onOpenSettings}
                        reloadKey={referenceReload}
                      />
                    ) : expandedKanji != null && kanjiReference === "rtk" ? (
                      // RTK has no radicals, so there is no level below its page to open.
                      <RtkKanjiPanel
                        character={expandedKanji}
                        showBack={false}
                        scrollable={false}
                        embedded
                      />
                    ) : expandedKanji != null ? (
                      <>
                        <WaniKaniPanel
                          target={{kind: "kanji", character: expandedKanji}}
                          showBack={false}
                          scrollable={false}
                          compact={false}
                          embedded
                          onRadical={onRadical}
                          onSettings={onOpenSettings}
                          reloadKey={referenceReload}
                        />
                        {/* One level deeper: the radical is a page opened inside the kanji's
                            page, so the kanji panel above stands still while it reveals. */}
                        <View style={styles.radicalSlot}>
                          <DetailsReveal
                            open={expandedRadical != null}
                            pageKey={String(expandedRadical)}
                          >
                            {expandedRadical == null ? null : (
                              <View style={styles.radicalIndent}>
                                <WaniKaniPanel
                                  target={{kind: "radical", id: expandedRadical}}
                                  showBack={false}
                                  scrollable={false}
                                  compact={false}
                                  embedded
                                  onRadical={onRadical}
                                  onSettings={onOpenSettings}
                                  reloadKey={referenceReload}
                                />
                              </View>
                            )}
                          </DetailsReveal>
                        </View>
                      </>
                    ) : null}
                  </View>
                )}
              </DetailsReveal>
            </View>
          </View>
        )}
        </View>
      </ScrollView>

      {/* Pinned: the honest notes, then the one action the reader has right now. It carries the
          navigation-bar inset itself, so the row sits clear of the gesture band. */}
      <ActionFooter bottomInset={insets.bottom} onHeightChange={setFooterHeight}>
        {session.revealed && card.typedAnswer && (
          <>
            <Text style={[typeScale.bodySmall, styles.note, {color: colors.onSurfaceVariant}]}>
              This card expects typed input. Saten shows the answer as Anki renders it, but the
              interactive comparison is not supported here, so rate it yourself.
            </Text>
            <View style={styles.gapS} />
          </>
        )}
        {/* A card this app cannot draw — one whose content is media — is complete in AnkiDroid, so
            the way there is offered exactly when there is something Saten is not showing. */}
        {showMediaNote && (
          <PressableScale
            accessibilityRole="button"
            accessibilityLabel="Open in Anki"
            onPress={openAnkiDroid}
            style={styles.mediaAction}
          >
            <Text style={[typeScale.labelMedium, {color: colors.accent}]}>
              This card has media. Open in Anki
            </Text>
          </PressableScale>
        )}
        {!session.revealed ? (
          // The reveal is an ordinary control: the flash answers the tap, and the tick every button
          // plays rides with it.
          <FilledAction label="Show answer" disabled={busy} onPress={onReveal} />
        ) : (
          <RatingBar
            labels={session.buttonLabels}
            enabled={!busy}
            mode={session.reviewButtons}
            onGrade={(ease) => {
              // The rating that goes back is also what the card flashes with: "Again" is
              // the one answer that means the card was not known.
              const sound = ratingSoundFor(ease, session.buttonLabels.length);
              if (sound != null) void SatenHaptics.play(sound).catch(() => {});
              setFlashTint(ease === 1 ? colors.error : colors.accent);
              onGrade(ease);
            }}
          />
        )}
        {busy && !undoing && (
          <View style={styles.gapS}>
            <BusyRow message="Saving to Anki" />
          </View>
        )}
      </ActionFooter>

      {deleteToken === session.token && (
        <DialogShell
          title="Delete this note?"
          onDismiss={() => setDeleteToken(null)}
          actions={
            <>
              <Button variant="text" label="Cancel" onPress={() => setDeleteToken(null)} />
              <Button
                variant="destructive"
                label="Delete"
                onPress={() => {
                  setDeleteToken(null);
                  onCardAction("delete");
                }}
              />
            </>
          }
        >
          <Text style={[typeScale.bodyMedium, {color: colors.onSurface}]}>
            The note, all of its cards and their review history are deleted from Anki. This can't
            be undone.
          </Text>
        </DialogShell>
      )}
    </View>
  );
}

function SentenceCardView({
  theme,
  card,
  revealed,
  contentWidth,
  showImage,
  kanjiInteractive,
  selectedKanji,
  onKanji,
}: {
  theme: Theme;
  card: SentenceCard;
  revealed: boolean;
  contentWidth: number;
  showImage: boolean;
  kanjiInteractive: boolean;
  selectedKanji: string | null;
  onKanji: (character: string) => void;
}) {
  const {colors} = theme;
  const typography = useMemo(
    () => frontTypography(sentenceTypographyHtml(card.segments), contentWidth),
    [card.segments, contentWidth]
  );
  const plainSentence = useMemo(
    () => card.segments.map((segment) => segment.text).join(""),
    [card.segments]
  );
  const [dictFurigana, setDictFurigana] = useState<FuriganaSpan[]>([]);
  useEffect(() => {
    let active = true;
    setDictFurigana([]);
    lookupFurigana(plainSentence)
      .then((spans) => {
        if (active) setDictFurigana(Array.isArray(spans) ? spans : []);
      })
      .catch(() => {
        if (active) setDictFurigana([]);
      });
    return () => {
      active = false;
    };
  }, [plainSentence]);
  const furiganaSpans = useMemo(
    () =>
      revealed
        ? mergeSentenceFurigana(card.segments, card.expression, card.reading, dictFurigana)
        : [],
    [revealed, card.segments, card.expression, card.reading, dictFurigana]
  );
  const showFurigana = revealed && furiganaSpans.length > 0;
  const lines = useMemo(
    () =>
      showFurigana
        ? layoutSentenceLinesWithFurigana(card.segments, furiganaSpans)
        : layoutSentenceLines(card.segments),
    [card.segments, furiganaSpans, showFurigana]
  );
  const sentenceLineHeight = Math.max(Math.round(typography.size * 1.65), 36);
  const rubyBaseLineHeight = Math.max(Math.round(typography.size * 1.28), 32);
  const furiganaFontSize = Math.max(10, Math.round(typography.size * 0.42));
  const furiganaLineHeight = Math.max(13, Math.round(typography.size * 0.52));
  const baseTextStyle = useMemo(
    () => ({
      fontFamily: typeScale.bodyMedium.fontFamily,
      fontWeight: typeScale.bodyMedium.fontWeight,
      fontSize: typography.size,
      lineHeight: showFurigana ? rubyBaseLineHeight : sentenceLineHeight,
      color: colors.onSurface,
    }),
    [typography.size, showFurigana, rubyBaseLineHeight, sentenceLineHeight, colors.onSurface]
  );
  const furiganaTextStyle = useMemo(
    () => ({
      fontFamily: typeScale.bodyMedium.fontFamily,
      fontWeight: typeScale.bodyMedium.fontWeight,
      fontSize: furiganaFontSize,
      lineHeight: furiganaLineHeight,
      color: colors.onSurfaceVariant,
    }),
    [furiganaFontSize, furiganaLineHeight, colors.onSurfaceVariant]
  );
  const targetStyle = useMemo(
    () => ({
      fontWeight: typeScale.titleLarge.fontWeight,
      color: colors.accent,
      textDecorationLine: "underline" as const,
      textDecorationColor: colors.accent,
    }),
    [colors.accent]
  );
  const selectedStyle = useMemo(
    () => ({
      backgroundColor: colors.primaryContainer,
      color: colors.onPrimaryContainer,
    }),
    [colors.primaryContainer, colors.onPrimaryContainer]
  );
  const selectedTargetStyle = useMemo(
    () => ({
      backgroundColor: colors.primaryContainer,
      color: colors.onPrimaryContainer,
      textDecorationColor: colors.onPrimaryContainer,
    }),
    [colors.primaryContainer, colors.onPrimaryContainer]
  );

  const renderPiece = (piece: SentencePiece, pieceKey: string) => {
    if (kanjiInteractive && piece.kanji) {
      const isSelected = selectedKanji === piece.text;
      return (
        <KanjiButton
          key={pieceKey}
          character={piece.text}
          selected={isSelected}
          onPress={onKanji}
        >
          <Text
            numberOfLines={1}
            ellipsizeMode="clip"
            textBreakStrategy="simple"
            android_hyphenationFrequency="none"
            style={[
              baseTextStyle,
              styles.sentencePiece,
              piece.target ? targetStyle : null,
              isSelected
                ? piece.target
                  ? selectedTargetStyle
                  : selectedStyle
                : null,
            ]}
          >
            {piece.text}
          </Text>
        </KanjiButton>
      );
    }
    return (
      <Text
        key={pieceKey}
        numberOfLines={1}
        ellipsizeMode="clip"
        textBreakStrategy="simple"
        android_hyphenationFrequency="none"
        importantForAccessibility={kanjiInteractive ? "no" : "auto"}
        accessibilityElementsHidden={kanjiInteractive}
        style={[baseTextStyle, styles.sentencePiece, piece.target ? targetStyle : null]}
      >
        {piece.text}
      </Text>
    );
  };

  return (
    <View>
      <View
        accessible={!kanjiInteractive}
        accessibilityLabel={plainSentence}
        importantForAccessibility="yes"
        style={styles.sentenceLines}
      >
        {lines.map((line, lineIndex) => (
          <View
            key={lineIndex}
            style={[
              styles.sentenceLine,
              showFurigana ? styles.sentenceLineRuby : null,
              line.length === 0 ? {minHeight: sentenceLineHeight} : null,
            ]}
          >
            {line.map((unit, unitIndex) => (
              <View
                key={unitIndex}
                style={[styles.sentenceUnit, showFurigana ? styles.sentenceUnitRuby : null]}
              >
                {unit.map((node, nodeIndex) => {
                  const nodeKey = `${lineIndex}-${unitIndex}-${nodeIndex}`;
                  if (isRubyNode(node)) {
                    const allTarget = node.pieces.every((piece) => piece.target);
                    return (
                      <View key={nodeKey} style={styles.sentenceRuby}>
                        <Text
                          numberOfLines={1}
                          ellipsizeMode="clip"
                          textBreakStrategy="simple"
                          android_hyphenationFrequency="none"
                          importantForAccessibility="no"
                          accessibilityElementsHidden
                          style={[
                            furiganaTextStyle,
                            styles.sentencePiece,
                            allTarget ? {color: colors.accent} : null,
                          ]}
                        >
                          {node.reading}
                        </Text>
                        <View style={styles.sentenceRubyBase}>
                          {node.pieces.map((piece, pieceIndex) =>
                            renderPiece(piece, `${nodeKey}-${pieceIndex}`)
                          )}
                        </View>
                      </View>
                    );
                  }
                  return renderPiece(node, nodeKey);
                })}
              </View>
            ))}
          </View>
        ))}
      </View>
      {showImage && card.image != null && (
        <View style={styles.sentenceImage}>
          <SentenceCardImage filename={card.image} theme={theme} />
        </View>
      )}
      {revealed && (
        <View style={[styles.sentenceAnswer, {borderTopColor: colors.outlineVariant}]}>
          <StructuredAnkiAnswer
            theme={theme}
            fields={card}
            kanjiInteractive={kanjiInteractive}
            selectedKanji={selectedKanji}
            onKanji={onKanji}
          />
        </View>
      )}
    </View>
  );
}

function SentenceCardImage({
  filename,
  theme,
}: {
  filename: string;
  theme: Theme;
}) {
  const {colors} = theme;
  const [height, setHeight] = useState<number | null>(null);
  const document = useMemo(
    () => sentenceImageDocument(filename, colors.background, shape.small),
    [filename, colors.background]
  );
  return (
    <View accessible accessibilityLabel="Card image">
      <SatenCardWebView
        document={document}
        backgroundColor={colors.background}
        mode="card"
        onCardHeight={setHeight}
        style={{width: "100%", height: height ?? 1}}
      />
    </View>
  );
}

/** The card's own HTML, drawn by AnkiDroid's renderer on Saten's surface rather than AnkiDroid's
 *  white one. The view can do nothing but draw; the document is built once per side and cached
 *  by the native view, so recomposing never reloads the card. */
function CardHtml({
  theme,
  card,
  revealed,
  contentWidth,
}: {
  theme: Theme;
  card: {css: string; question: string; answer: string; ord: number};
  revealed: boolean;
  contentWidth: number;
}) {
  const {colors} = theme;
  const [height, setHeight] = useState<number | null>(null);
  const document = useMemo(
    () =>
      cardDocument(
        card.css,
        revealed ? card.answer : card.question,
        card.ord,
        colors.onSurface,
        colors.background,
        colors.outlineVariant,
        !revealed,
        contentWidth,
        colors.accent
      ),
    [
      card.css,
      card.answer,
      card.question,
      card.ord,
      colors.onSurface,
      colors.background,
      colors.outlineVariant,
      colors.accent,
      revealed,
      contentWidth,
    ]
  );
  return (
    <View accessible accessibilityLabel="Card">
      <SatenCardWebView
        document={document}
        backgroundColor={colors.background}
        mode="card"
        onCardHeight={setHeight}
        style={{width: "100%", height: height ?? 1}}
      />
    </View>
  );
}

/**
 * The word's example sentences behind one accessible disclosure, so the answer stays short until
 * they are asked for. The corpus is the source; the note's own sentence stands in while the corpus
 * is being read, when it has nothing for the word, and when it cannot be read. Both are on the
 * device, so this never needs a connection.
 */
function ExampleSentences({
  theme,
  term,
  storedSentence,
  expanded,
  onToggle,
}: {
  theme: Theme;
  term: string | null;
  storedSentence: string | null;
  expanded: boolean;
  onToggle: () => void;
}) {
  const {colors} = theme;
  const {examples, failed} = useExampleSentences(term);
  const noteLines = (examples == null || examples.length === 0) && storedSentence != null
    ? displayAnkiField(storedSentence)
        .split("\n")
        .map((line) => ({japanese: line.trim()}))
        .filter((line) => line.japanese !== "")
    : [];

  return (
    <View style={styles.examples}>
      <PressableScale
        accessibilityRole="button"
        accessibilityLabel="Example sentences"
        accessibilityState={{expanded}}
        onPress={onToggle}
        style={[styles.examplesDisclosure, {borderColor: colors.outlineVariant}]}
      >
        <Text style={[typeScale.titleSmall, styles.examplesTitle, {color: colors.onSurface}]}>Example sentences</Text>
        <DisclosureChevron expanded={expanded} color={colors.onSurfaceVariant} />
      </PressableScale>
      <Collapsible expanded={expanded}>
        <View>
          {noteLines.length > 0 ? (
            <ReferenceExampleList examples={noteLines} />
          ) : (
            <ExampleSentencesBody
              examples={examples}
              failed={failed}
              failedMessage="Could not read example sentences."
            />
          )}
        </View>
      </Collapsible>
    </View>
  );
}

/** One kanji as its own TalkBack button; the sentence and the headword share it so they read alike. */
function KanjiButton({
  character,
  selected,
  onPress,
  children,
}: {
  character: string;
  selected: boolean;
  onPress: (character: string) => void;
  children: ReactNode;
}) {
  return (
    <Pressable
      accessibilityRole="button"
      accessibilityLabel={`${character}, open kanji details`}
      accessibilityState={{selected}}
      onPress={() => onPress(character)}
    >
      {children}
    </Pressable>
  );
}

function StructuredAnkiAnswer({
  theme,
  fields,
  kanjiInteractive,
  selectedKanji,
  onKanji,
}: {
  theme: Theme;
  fields: {expression: string; reading: string; meaning: string};
  kanjiInteractive: boolean;
  selectedKanji: string | null;
  onKanji: (character: string) => void;
}) {
  const {colors} = theme;
  const [glossHtml, posHtml] = fields.meaning.split(/<br\s*\/?><small>/i, 2);
  const partOfSpeech = displayAnkiField(posHtml?.replace(/<\/small>.*$/i, "") ?? "");
  const senses = splitAnkiSenses(displayAnkiField(glossHtml ?? ""));
  const expression = displayAnkiField(fields.expression);
  const reading = displayAnkiField(fields.reading);
  // A kana word's reading is the word itself, which is not said twice.
  const showReading = reading !== "" && reading !== expression;
  const headwordLines = useMemo(() => headwordRuns(expression), [expression]);
  const hasKanji = headwordLines.some((line) => line.some((run) => run.kanji));
  const interactiveHeadword = kanjiInteractive && hasKanji;
  return (
    <View>
      {interactiveHeadword ? (
        <View>
          {headwordLines.map((line, lineIndex) => (
            <View
              key={lineIndex}
              style={[
                styles.answerHeadwordRow,
                line.length === 0 ? {minHeight: typeScale.displayMedium.lineHeight} : null,
              ]}
            >
              {line.map((run, runIndex) =>
                run.kanji ? (
                  <KanjiButton
                    key={runIndex}
                    character={run.text}
                    selected={selectedKanji === run.text}
                    onPress={onKanji}
                  >
                    <Text
                      style={[
                        typeScale.displayMedium,
                        {color: colors.onSurface},
                        selectedKanji === run.text
                          ? {
                              backgroundColor: colors.primaryContainer,
                              color: colors.onPrimaryContainer,
                            }
                          : null,
                      ]}
                    >
                      {run.text}
                    </Text>
                  </KanjiButton>
                ) : (
                  <Text
                    key={runIndex}
                    importantForAccessibility={showReading ? "no" : "auto"}
                    accessibilityElementsHidden={showReading}
                    style={[typeScale.displayMedium, {color: colors.onSurface}]}
                  >
                    {run.text}
                  </Text>
                )
              )}
            </View>
          ))}
          {showReading && (
            <Text
              accessibilityLabel={`${expression}, ${reading}`}
              style={[
                typeScale.readingLine,
                styles.answerHeadword,
                styles.answerReading,
                {color: colors.onSurfaceVariant},
              ]}
            >
              {reading}
            </Text>
          )}
        </View>
      ) : (
        <View
          accessible
          accessibilityLabel={showReading ? `${expression}, ${reading}` : expression}
        >
          <Text style={[typeScale.displayMedium, styles.answerHeadword, {color: colors.onSurface}]}>
            {expression}
          </Text>
          {showReading && (
            <Text
              style={[
                typeScale.readingLine,
                styles.answerHeadword,
                styles.answerReading,
                {color: colors.onSurfaceVariant},
              ]}
            >
              {reading}
            </Text>
          )}
        </View>
      )}
      {/* The card holds a dictionary word, so its meanings are the word page's own section. */}
      {senseLines(senses).length > 0 && (
        <View style={styles.answerMeanings}>
          <MeaningSection
            glosses={senses}
            partsOfSpeech={partOfSpeech !== "" ? [partOfSpeech] : []}
            ruled={false}
          />
        </View>
      )}
    </View>
  );
}

function displayAnkiField(value: string): string {
  return value
    .replace(/<br\s*\/?\s*>/gi, "\n")
    .replace(/<\/?small\s*>/gi, "")
    .replace(/&amp;/g, "&")
    .replace(/&lt;/g, "<")
    .replace(/&gt;/g, ">")
    .replace(/&quot;/g, '"')
    .replace(/&#39;|&apos;/g, "'")
    .trim();
}

/** Nothing is due: the deck is finished for now, which is not the same as a failure. */
function DoneView({
  theme,
  deckName,
  busy,
  canUndo,
  onUndo,
  onFinish,
}: {
  theme: Theme;
  deckName: string;
  busy: boolean;
  /** Whether the last rating is still held on the device. */
  canUndo: boolean;
  onUndo: () => void;
  onFinish: () => void;
}) {
  const {colors} = theme;
  const insets = useSafeAreaInsets();
  const {width} = useWindowDimensions();
  const contentInset = contentInsetFor(width);
  return (
    <View style={[styles.screen, {backgroundColor: colors.background, paddingTop: insets.top}]}>
      <SubHeader
        title={deckName}
        action={
          <OverflowMenu
            accessibilityLabel="Review options"
            items={[
              {icon: "undo", label: "Undo last rating", disabled: !canUndo || busy, onPress: onUndo},
            ]}
          />
        }
        onBack={onFinish}
      />
      <ScrollView
        showsVerticalScrollIndicator={false}
        showsHorizontalScrollIndicator={false}
        style={styles.screen}
        contentContainerStyle={stateBody(insets.bottom, contentInset)}
      >
        <StateBlock
          mark={<Icon name="check_circle" size={34} color={colors.success} />}
          title="All caught up"
          body={`Nothing is due in ${deckName}.`}
        >
          <FilledAction label="Back to Review" disabled={busy} onPress={onFinish} />
        </StateBlock>
      </ScrollView>
    </View>
  );
}

/** WaniKani could not be read: what happened, and the one action that can follow it. */
function WaniKaniFailedView({
  theme,
  step,
  busy,
  onBack,
  onRetry,
}: {
  theme: Theme;
  step: Extract<ReviewStep, {kind: "wkFailed"}>;
  busy: boolean;
  onBack: () => void;
  onRetry: () => void;
}) {
  const {colors} = theme;
  const insets = useSafeAreaInsets();
  const {width} = useWindowDimensions();
  const contentInset = contentInsetFor(width);
  return (
    <View style={[styles.screen, {backgroundColor: colors.background, paddingTop: insets.top}]}>
      <SubHeader title="WaniKani" onBack={onBack} />
      <ScrollView
        showsVerticalScrollIndicator={false}
        showsHorizontalScrollIndicator={false}
        style={styles.screen}
        contentContainerStyle={stateBody(insets.bottom, contentInset)}
      >
        <StateBlock
          mark={<Icon name="cloud_off" size={30} color={colors.onSurfaceVariant} />}
          title="Reviews unavailable"
          body={WANIKANI_FAILURE_LABELS[step.failure]}
          note={
            step.retryAfterSeconds == null
              ? undefined
              : `WaniKani asked Saten to wait ${step.retryAfterSeconds} seconds before asking again.`
          }
        >
          <FilledAction label="Try again" disabled={busy} onPress={onRetry} />
        </StateBlock>
      </ScrollView>
    </View>
  );
}

/** Something went wrong inside Anki: what it was, and the one action that can follow it. */
function FailedView({
  theme,
  step,
  busy,
  onBack,
  onRetry,
  onChangeDeck,
}: {
  theme: Theme;
  step: Extract<ReviewStep, {kind: "failed"}>;
  busy: boolean;
  onBack: () => void;
  onRetry: () => void;
  onChangeDeck: () => void;
}) {
  const {colors} = theme;
  const insets = useSafeAreaInsets();
  const {width} = useWindowDimensions();
  const contentInset = contentInsetFor(width);
  return (
    <View style={[styles.screen, {backgroundColor: colors.background, paddingTop: insets.top}]}>
      <SubHeader title="Anki" onBack={onBack} />
      <ScrollView
        showsVerticalScrollIndicator={false}
        showsHorizontalScrollIndicator={false}
        style={styles.screen}
        contentContainerStyle={stateBody(insets.bottom, contentInset)}
      >
        <StateBlock
          mark={<Icon name="error" size={30} color={colors.error} />}
          title="Something went wrong"
          body={failureMessage(step.failure, step.detail)}
          note={
            step.unsent > 0
              ? "Ratings not yet sent to Anki are saved on this phone. Saten will try them again."
              : undefined
          }
        >
          <FilledAction
            label="Try again"
            disabled={busy}
            onPress={onRetry}
          />
          {step.failure === "PROVIDER" && (
            <OutlinedButton label="Open Anki" onPress={openAnkiDroid} />
          )}
          <OutlinedButton label="Change deck" disabled={busy} onPress={onChangeDeck} />
        </StateBlock>
      </ScrollView>
    </View>
  );
}

const styles = StyleSheet.create({
  screen: {flex: 1},
  centred: {...CONTENT_COLUMN, flexGrow: 1, alignItems: "center", justifyContent: "center"},
  textAction: {
    minHeight: 48,
    paddingHorizontal: spacing.m,
    alignItems: "center",
    justifyContent: "center",
  },
  // The reading surface starts at the top of the step area and grows with the card. Nothing centres
  // it: revealing the answer then adds to what is already on screen, below it, instead of moving
  // the question the reader is looking at — which is what "in place" means here. A taller card
  // simply scrolls.
  deckSpace: {
    paddingTop: spacing.m,
  },
  deckContent: CONTENT_COLUMN,
  // The card's own box, so the answer flash has something to cover. No surface, no radius and no
  // padding of its own: the note type's text sits directly on the screen's background, and the
  // WebView measures itself, so the box is exactly as tall as the card.
  cardBox: {marginTop: spacing.m, width: "100%"},
  detailsTop: {marginTop: spacing.s},
  detailsWidth: {width: "100%"},
  radicalSlot: {marginTop: spacing.s},
  radicalIndent: {marginStart: spacing.xl},
  note: {marginBottom: spacing.s},
  mediaAction: {minHeight: 40, justifyContent: "center", marginBottom: spacing.s},
  examples: {marginTop: spacing.l},
  examplesDisclosure: {
    minHeight: 56,
    flexDirection: "row",
    alignItems: "center",
    justifyContent: "space-between",
    borderTopWidth: 1,
    borderBottomWidth: 1,
  },
  examplesTitle: {flex: 1},
  waniKaniSection: {marginTop: spacing.xl},
  waniKaniTitle: {marginBottom: spacing.s},
  referenceGroupSpaced: {marginTop: spacing.l},
  // The answer's headword block mirrors the question side, which centres the front word: the
  // expression and its reading are centred together, and the meaning below stays left-aligned.
  answerHeadword: {textAlign: "center"},
  answerHeadwordRow: {
    flexDirection: "row",
    flexWrap: "wrap",
    justifyContent: "center",
    alignItems: "center",
  },
  answerReading: {marginTop: spacing.s},
  answerMeanings: {marginTop: spacing.l},
  sentenceLines: {width: "100%"},
  sentenceLine: {
    flexDirection: "row",
    flexWrap: "wrap",
    justifyContent: "center",
    alignItems: "center",
  },
  sentenceLineRuby: {
    alignItems: "flex-end",
    rowGap: spacing.xs,
  },
  sentenceUnit: {
    flexDirection: "row",
    flexWrap: "nowrap",
    alignItems: "center",
    maxWidth: "100%",
  },
  sentenceUnitRuby: {
    alignItems: "flex-end",
  },
  sentenceRuby: {
    alignItems: "center",
    justifyContent: "flex-end",
  },
  sentenceRubyBase: {
    flexDirection: "row",
    flexWrap: "nowrap",
    alignItems: "flex-end",
  },
  sentencePiece: {flexShrink: 0},
  sentenceImage: {marginTop: spacing.l, width: "100%"},
  sentenceAnswer: {
    marginTop: spacing.xl,
    paddingTop: spacing.xl,
    borderTopWidth: 1,
  },
  gapS: {height: spacing.s},
});
