/**
 * Saten / Gaten — compact single-word dictionary popup inside the lookup overlay.
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

import React, {useCallback, useEffect, useMemo, useRef, useState} from "react";
import {
  BackHandler,
  Dimensions,
  type GestureResponderEvent,
  type LayoutRectangle,
  Pressable,
  ScrollView,
  StyleSheet,
  Text,
  View,
} from "react-native";
import {GestureHandlerRootView} from "react-native-gesture-handler";
import Animated, {
  FadeIn,
  FadeOut,
  SlideInDown,
  SlideOutDown,
  useReducedMotion,
} from "react-native-reanimated";
import {SafeAreaProvider, useSafeAreaInsets} from "react-native-safe-area-context";
import {Button, Icon, distinctIdeographs} from "../components";
import {Collapsible, DisclosureChevron} from "../Collapsible";
import {PressableScale, heldTone} from "../PressableScale";
import {useTheme, ThemeProvider} from "../theme";
import {spacing, typeScale} from "../tokens";
import {
  WordKanjiSection,
} from "../search/WordDetailScreen";
import {ExampleSentencesBody, useExampleSentences} from "../reference/ReferenceExamples";
import {GlossText} from "../reference/ReferenceText";
import {capitaliseGloss, senseLines} from "../search/meaningList";
import {SearchKanjiScreen, SearchRadicalScreen, SearchVocabularyScreen} from "../search/ReferenceScreen";
import {kanjiReferenceLabel, showKanjiStrip, useKanjiReferenceSource} from "../kanjiReference";
import {AnkiCardCustomizer, type AnkiCardSentenceContext} from "../search/AnkiCardCustomizer";
import {RemoveFromAnkiConfirm} from "../search/RemoveFromAnkiConfirm";
import {useAnkiExport, type AnkiExport, type ExportContext, type ExportState} from "../search/useAnkiExport";
import {BusySpinner, LoadingLine} from "../review/review-ui";
import {displayHeadword, type SearchResult} from "../../native/GatenDict";
import * as GatenAnki from "../../native/GatenAnki";
import type {AnkiDeckResult} from "../../native/GatenAnki";
import * as GatenDict from "../../native/GatenDict";
import * as GatenWaniKani from "../../native/GatenWaniKani";
import * as store from "../search/searchStore";
import * as bridge from "../../native/GatenLookupSheet";
import {sheetCounting} from "./lookupCounting";

/** A nested reference page opened from a kanji tile, popped by Back before closing the popup. */
type ReferenceTarget =
  | {kind: "kanji"; character: string}
  | {kind: "radical"; id: number}
  | {kind: "vocabulary"; word: string};

const COMPACT_PREVIEW_SENSES = 4;

function compactPartOfSpeech(label: string): string {
  const shortLabel = label.split("(")[0].trim();
  return /^expressions?$/i.test(shortLabel) ? "Expression" : shortLabel;
}

function LookupSheetRoot({initialProps}: {initialProps: Record<string, unknown>}) {
  const {colors} = useTheme();
  const insets = useSafeAreaInsets();
  const reducedMotion = useReducedMotion();
  const anki = useAnkiExport();

  // Seed directly from native's initialProps so warm surface opens render on frame 1 without
  // waiting for the async ready/publish round-trip.
  const [state, setState] = useState<bridge.LookupSheetState>(() => bridge.parseState(initialProps));
  const sessionId = typeof initialProps.sessionId === "string" ? initialProps.sessionId : undefined;
  const [references, setReferences] = useState<ReferenceTarget[]>([]);
  const [wanikaniConfigured, setWanikaniConfigured] = useState(false);
  const [customizerOpen, setCustomizerOpen] = useState(false);

  const screen = useRef(Dimensions.get("screen")).current;
  const landscape = screen.width > screen.height;
  const screenHeight = screen.height;
  // Compact popup: shrink-wraps to the word's own content and caps below half the screen so the
  // scanned text above stays visible. Nested reference/customizer views get a taller shell.
  const compactMaxHeight = Math.round(screenHeight * (landscape ? 0.50 : 0.46));
  const expandedHeight = Math.round(screenHeight * (landscape ? 0.78 : 0.72));

  useEffect(() => {
    const belongs = (parsed: bridge.LookupSheetState) =>
      sessionId == null || parsed.sessionId === sessionId;
    const subscription = bridge.addLookupSheetStateListener((raw) => {
      const parsed = bridge.parseState(raw);
      if (!belongs(parsed)) return;
      setState(parsed);
      setReferences([]);
      setCustomizerOpen(false);
    });
    bridge.ready();
    return () => {
      subscription.remove();
    };
  }, [sessionId]);

  useEffect(() => {
    return () => bridge.setTextEntryActive(false);
  }, []);

  const closeReference = useCallback(() => {
    setReferences((stack) => stack.slice(0, -1));
  }, []);

  useEffect(() => {
    const subscription = BackHandler.addEventListener("hardwareBackPress", () => {
      if (customizerOpen) {
        setCustomizerOpen(false);
      } else if (references.length > 0) {
        closeReference();
      } else {
        // Dismisses ONLY the word popup back to the active Saten scan frame.
        bridge.close();
      }
      return true;
    });
    return () => subscription.remove();
  }, [closeReference, customizerOpen, references.length]);

  const selectedWord = state.words[state.selected] ?? state.words[0] ?? null;
  const displayedEntry = useMemo<SearchResult | null>(() => {
    return selectedWord?.entries[0] ?? null;
  }, [selectedWord]);

  const sentenceContext = useMemo<AnkiCardSentenceContext | undefined>(() => {
    if (displayedEntry == null || selectedWord == null) return undefined;
    return {
      sentence: selectedWord.context,
      surface: selectedWord.surface,
      start: selectedWord.start,
      end: selectedWord.end,
      sentenceBoxes: selectedWord.sentenceBoxes,
      cropToSentence: state.cropToSentence,
      inOverlay: true,
    };
  }, [displayedEntry, selectedWord, state.cropToSentence]);

  useEffect(() => {
    if (displayedEntry == null) return;
    setCustomizerOpen(false);
    void GatenWaniKani.isConfigured().then(setWanikaniConfigured);
    void anki.prepareExport(
      displayedEntry,
      selectedWord != null
        ? {
            sentence: selectedWord.context,
            surface: selectedWord.surface,
            start: selectedWord.start,
            end: selectedWord.end,
            sentenceBoxes: selectedWord.sentenceBoxes,
            cropToSentence: state.cropToSentence,
          }
        : undefined,
    );
  }, [displayedEntry, selectedWord, state.cropToSentence]);

  const rememberedIds = useRef(new Set<number>());
  const countedIds = useRef(new Set<number>());
  const [lookupCount, setLookupCount] = useState<{entryId: number; count: number} | null>(null);
  useEffect(() => {
    if (displayedEntry == null) return;
    let cancelled = false;
    const entry = displayedEntry;
    const counting =
      state.mode === "hidden"
        ? {tally: null, remember: false}
        : sheetCounting({
            searchedOrigin: null,
            picked: false,
            selected: state.selected,
            touched: state.touched,
            wordCount: state.words.length,
          });
    if (counting.remember && !rememberedIds.current.has(entry.id)) {
      rememberedIds.current.add(entry.id);
      void GatenDict.rememberLookup(entry).catch((error: unknown) => {
        rememberedIds.current.delete(entry.id);
        console.warn("Could not save the recent word lookup", error);
      });
    }
    const readCount = () => {
      void GatenDict.lookupCount(entry.id)
        .then((count) => {
          if (!cancelled) setLookupCount({entryId: entry.id, count});
        })
        .catch((error: unknown) => console.warn("Could not read the lookup count", error));
    };
    if (counting.tally != null && !countedIds.current.has(entry.id)) {
      countedIds.current.add(entry.id);
      void GatenDict.recordLookup(entry, counting.tally)
        .catch((error: unknown) => {
          countedIds.current.delete(entry.id);
          console.warn("Could not count the word lookup", error);
        })
        .finally(readCount);
    } else {
      readCount();
    }
    return () => {
      cancelled = true;
    };
  }, [displayedEntry, state.mode, state.selected, state.touched, state.words.length]);

  const reference = references[references.length - 1];
  const referenceKey =
    reference == null
      ? "entry"
      : reference.kind === "kanji"
        ? `kanji:${reference.character}`
        : reference.kind === "vocabulary"
          ? `vocabulary:${reference.word}`
          : `radical:${reference.id}`;

  const panelFrame = useRef<LayoutRectangle | null>(null);
  const onBackdropPress = useCallback(
    (event: GestureResponderEvent) => {
      const panel = panelFrame.current;
      if (panel == null) return;
      const {locationX, locationY} = event.nativeEvent;
      const inside =
        locationX >= panel.x &&
        locationX <= panel.x + panel.width &&
        locationY >= panel.y &&
        locationY <= panel.y + panel.height;
      if (inside) return;
      if (customizerOpen) setCustomizerOpen(false);
      else if (references.length > 0) closeReference();
      else bridge.close();
    },
    [closeReference, customizerOpen, references.length],
  );

  if (state.mode === "hidden") return null;

  const needsTallShell = reference != null || customizerOpen;

  return (
    <View
      style={[
        styles.backdrop,
        {paddingBottom: insets.bottom + 10, paddingHorizontal: 12},
      ]}
      pointerEvents="box-none"
    >
      <Pressable
        style={StyleSheet.absoluteFill}
        accessible={false}
        importantForAccessibility="no"
        onPress={onBackdropPress}
      />
      <Animated.View
        entering={reducedMotion ? undefined : SlideInDown.duration(160)}
        exiting={reducedMotion ? undefined : SlideOutDown.duration(140)}
        onLayout={(event) => {
          panelFrame.current = event.nativeEvent.layout;
        }}
        style={[
          styles.panel,
          {
            backgroundColor: colors.surface,
            borderColor: colors.outlineVariant,
            maxWidth: landscape ? 440 : 460,
          },
          needsTallShell ? {height: expandedHeight} : {maxHeight: compactMaxHeight},
        ]}
      >
        {reference != null ? (
          <Animated.View
            key={referenceKey}
            entering={reducedMotion ? undefined : FadeIn.duration(140)}
            exiting={reducedMotion ? undefined : FadeOut.duration(100)}
            style={styles.flex}
          >
            {reference.kind === "kanji" ? (
              <SearchKanjiScreen
                character={reference.character}
                onBack={closeReference}
                onOpenRadical={(id) => setReferences((s) => [...s, {kind: "radical", id}])}
                showSettings={false}
                overlay
              />
            ) : reference.kind === "vocabulary" ? (
              <SearchVocabularyScreen
                word={reference.word}
                onBack={closeReference}
                onOpenRadical={(id) => setReferences((s) => [...s, {kind: "radical", id}])}
                showSettings={false}
                overlay
              />
            ) : (
              <SearchRadicalScreen
                id={reference.id}
                onBack={closeReference}
                onOpenRadical={(id) => setReferences((s) => [...s, {kind: "radical", id}])}
                showSettings={false}
                overlay
              />
            )}
          </Animated.View>
        ) : displayedEntry == null ? (
          <CompactEmptyState kind={state.emptyKind} onClose={() => bridge.close()} />
        ) : (
          <CompactEntryDetail
            entry={displayedEntry}
            lookupCount={lookupCount?.entryId === displayedEntry.id ? lookupCount.count : null}
            anki={anki}
            sentenceContext={sentenceContext}
            wanikaniConfigured={wanikaniConfigured}
            onOpenKanji={(character) => setReferences((s) => [...s, {kind: "kanji", character}])}
            onOpenVocabulary={(word) => setReferences((s) => [...s, {kind: "vocabulary", word}])}
            onOpenCustomizer={() => setCustomizerOpen(true)}
            onClose={() => bridge.close()}
          />
        )}

        {customizerOpen && displayedEntry != null && references.length === 0 && (
          <AnkiCardCustomizer
            visible
            entry={displayedEntry}
            ankiSettings={anki.ankiSettings}
            sentenceContext={sentenceContext}
            onClose={() => setCustomizerOpen(false)}
            onAdd={(overrides) => {
              setCustomizerOpen(false);
              void anki.addToAnki(displayedEntry, overrides);
            }}
          />
        )}
      </Animated.View>
    </View>
  );
}

function CompactEmptyState({
  kind,
  onClose,
}: {
  kind: "noText" | "noMatches" | null;
  onClose: () => void;
}) {
  const {colors} = useTheme();
  return (
    <View style={styles.emptyCompact}>
      <Text style={[typeScale.bodyMedium, {color: colors.onSurfaceVariant, flex: 1}]}>
        {kind === "noMatches" ? "No dictionary match for this selection." : "No Japanese text found."}
      </Text>
      <Pressable
        accessibilityRole="button"
        accessibilityLabel="Close"
        onPress={onClose}
        style={styles.closeBtn}
      >
        <Icon name="close" size={18} color={colors.onSurfaceVariant} />
      </Pressable>
    </View>
  );
}

/** Focused, compact single-word card: headword + reading + close button, inline meanings, Anki action,
 * and collapsed-by-default spellings / examples so the popup stays small over the game. */
function CompactEntryDetail({
  entry,
  lookupCount,
  anki,
  sentenceContext,
  wanikaniConfigured,
  onOpenKanji,
  onOpenVocabulary,
  onOpenCustomizer,
  onClose,
}: {
  entry: SearchResult;
  lookupCount: number | null;
  anki: ReturnType<typeof useAnkiExport>;
  sentenceContext?: AnkiCardSentenceContext;
  wanikaniConfigured: boolean;
  onOpenKanji: (character: string) => void;
  onOpenVocabulary: (word: string) => void;
  onOpenCustomizer: () => void;
  onClose: () => void;
}) {
  const {colors} = useTheme();
  const kanjiReference = useKanjiReferenceSource();
  const exportState = anki.exportFor(entry.id);
  const entryScroll = useRef<ScrollView>(null);

  const headword = displayHeadword(entry);
  const readings = entry.kana.filter((r) => r !== headword);
  const posSummary = entry.pos[0]
    ? compactPartOfSpeech(entry.pos[0]).split(" / ")[0].replace(/s$/i, "")
    : null;
  const senses = useMemo(() => senseLines(entry.glosses), [entry.glosses]);
  const [sensesExpanded, setSensesExpanded] = useState(false);
  const [examplesOpen, setExamplesOpen] = useState(false);
  const [spellingsOpen, setSpellingsOpen] = useState(false);

  useEffect(() => {
    setSensesExpanded(false);
    setExamplesOpen(false);
    setSpellingsOpen(false);
  }, [entry.id]);

  const alternatives = useMemo(
    () => [...new Set(entry.kanji.filter((s) => s !== headword))],
    [entry.kanji, headword],
  );
  const hasHiddenSenses = senses.length > COMPACT_PREVIEW_SENSES;
  const visibleSenses = sensesExpanded || !hasHiddenSenses
    ? senses
    : senses.slice(0, COMPACT_PREVIEW_SENSES);

  return (
    <ScrollView
      ref={entryScroll}
      style={styles.entryScroll}
      contentContainerStyle={styles.entryContent}
      showsVerticalScrollIndicator={false}
    >
      {/* Headword + reading + inline close button */}
      <View style={[styles.headerRow, {borderBottomColor: colors.outlineVariant}]}>
        <View style={styles.headerText}>
          <View style={styles.headwordLine}>
            <Text style={[styles.headword, {color: colors.onSurface}]}>{headword}</Text>
            {readings.length > 0 && (
              <Text style={[styles.reading, {color: colors.onSurfaceVariant}]}>
                {readings.join("・")}
              </Text>
            )}
          </View>
          {(entry.common || posSummary != null || (lookupCount != null && lookupCount >= 2)) && (
            <Text style={[styles.metaLine, {color: colors.onSurfaceVariant}]}>
              {entry.common ? "Common" : null}
              {entry.common && posSummary ? " · " : null}
              {posSummary ? <Text style={{color: colors.primary}}>{posSummary}</Text> : null}
              {lookupCount != null && lookupCount >= 2
                ? `${entry.common || posSummary ? " · " : ""}${lookupCount}×`
                : null}
            </Text>
          )}
        </View>
        <Pressable
          accessibilityRole="button"
          accessibilityLabel="Close word popup"
          onPress={onClose}
          hitSlop={8}
          style={styles.closeBtn}
        >
          <Icon name="close" size={18} color={colors.onSurfaceVariant} />
        </Pressable>
      </View>

      {/* Compact inline meanings */}
      <View style={[styles.meaningsBlock, {borderBottomColor: colors.outlineVariant}]}>
        {senses.length === 0 ? (
          <Text style={[styles.senseBody, {color: colors.onSurfaceVariant}]}>
            No gloss for this entry.
          </Text>
        ) : (
          visibleSenses.map((synonyms, index) => (
            <View
              key={`s-${index}`}
              style={[
                styles.senseRow,
                index > 0 && {borderTopWidth: StyleSheet.hairlineWidth, borderTopColor: colors.outlineVariant},
              ]}
            >
              {senses.length > 1 && (
                <Text style={[styles.senseNum, {color: colors.onSurfaceVariant}]}>{index + 1}</Text>
              )}
              <Text style={[styles.senseText, {color: colors.onSurface}]}>
                <Text style={[styles.senseLead, {color: colors.accent}]}>
                  <GlossText>{capitaliseGloss(synonyms[0])}</GlossText>
                </Text>
                {synonyms.length > 1 && (
                  <Text style={[styles.senseRest, {color: colors.onSurfaceVariant}]}>
                    {" — "}
                    <GlossText>{synonyms.slice(1).join("; ")}</GlossText>
                  </Text>
                )}
              </Text>
            </View>
          ))
        )}
        {hasHiddenSenses && (
          <Pressable
            onPress={() => setSensesExpanded((v) => !v)}
            style={styles.moreToggle}
          >
            <Text style={[styles.moreToggleText, {color: colors.primary}]}>
              {sensesExpanded
                ? "Show fewer meanings"
                : `+ ${senses.length - COMPACT_PREVIEW_SENSES} more meanings`}
            </Text>
          </Pressable>
        )}
      </View>

      {/* Compact 1-tap Anki bar right under meanings */}
      <CompactAnkiBar
        entry={entry}
        anki={anki}
        exportState={exportState}
        sentenceContext={sentenceContext}
        onOpenCustomizer={onOpenCustomizer}
        onInlineConfirmLayout={() => entryScroll.current?.scrollToEnd()}
      />

      {/* Optional compact disclosures (collapsed by default) */}
      {alternatives.length > 0 && (
        <View style={[styles.disclosureBlock, {borderTopColor: colors.outlineVariant}]}>
          <Pressable
            onPress={() => setSpellingsOpen((v) => !v)}
            style={styles.disclosureHeader}
          >
            <Text style={[styles.disclosureLabel, {color: colors.onSurfaceVariant}]}>
              Other spellings ({alternatives.length})
            </Text>
            <DisclosureChevron expanded={spellingsOpen} size={16} color={colors.onSurfaceVariant} />
          </Pressable>
          <Collapsible expanded={spellingsOpen}>
            <Text style={[styles.disclosureBody, {color: colors.onSurface}]}>
              {alternatives.join("、")}
            </Text>
          </Collapsible>
        </View>
      )}

      <CompactExamplesDisclosure
        term={headword}
        expanded={examplesOpen}
        onToggle={() => setExamplesOpen((v) => !v)}
      />

      {showKanjiStrip(kanjiReference, wanikaniConfigured) && (
        <View style={[styles.kanjiWrap, {borderTopColor: colors.outlineVariant}]}>
          <WordKanjiSection
            flat
            label={kanjiReferenceLabel(kanjiReference)}
            characters={distinctIdeographs(headword)}
            vocabularyWord={headword}
            vocabularyReloadKey={wanikaniConfigured ? 1 : 0}
            onOpenKanji={onOpenKanji}
            onOpenVocabulary={onOpenVocabulary}
          />
        </View>
      )}
    </ScrollView>
  );
}

function CompactExamplesDisclosure({
  term,
  expanded,
  onToggle,
}: {
  term: string;
  expanded: boolean;
  onToggle: () => void;
}) {
  const {colors} = useTheme();
  const {examples, failed} = useExampleSentences(expanded ? term : null);

  return (
    <View style={[styles.disclosureBlock, {borderTopColor: colors.outlineVariant}]}>
      <Pressable onPress={onToggle} style={styles.disclosureHeader}>
        <Text style={[styles.disclosureLabel, {color: colors.onSurfaceVariant}]}>
          Example sentences
        </Text>
        <DisclosureChevron expanded={expanded} size={16} color={colors.onSurfaceVariant} />
      </Pressable>
      <Collapsible expanded={expanded}>
        <View style={styles.examplesInner}>
          <ExampleSentencesBody
            examples={examples}
            failed={failed}
            failedMessage="Could not read example sentences."
          />
        </View>
      </Collapsible>
    </View>
  );
}

function CompactAnkiBar({
  entry,
  anki,
  exportState,
  sentenceContext,
  onOpenCustomizer,
  onInlineConfirmLayout,
}: {
  entry: SearchResult;
  anki: AnkiExport;
  exportState: ExportState;
  sentenceContext?: AnkiCardSentenceContext;
  onOpenCustomizer: () => void;
  onInlineConfirmLayout: () => void;
}) {
  const {colors} = useTheme();
  const [deckOpen, setDeckOpen] = useState(false);
  const [decks, setDecks] = useState<AnkiDeckResult[] | null>(null);
  const [deckLoadFailed, setDeckLoadFailed] = useState(false);
  const [deckSaving, setDeckSaving] = useState(false);
  const [deckError, setDeckError] = useState<string | null>(null);

  if (anki.ankiStatus !== "ready") return null;

  const exportContext: ExportContext | undefined = sentenceContext
    ? {
        sentence: sentenceContext.sentence,
        surface: sentenceContext.surface,
        start: sentenceContext.start,
        end: sentenceContext.end,
        sentenceBoxes: sentenceContext.sentenceBoxes,
        cropToSentence: sentenceContext.cropToSentence,
      }
    : undefined;

  const removing = exportState.kind === "removing";
  const busy = exportState.kind === "checking" || exportState.kind === "busy" || removing;
  const enabled = exportState.kind === "idle" || exportState.kind === "failed";
  const celebrating = anki.celebrating === entry.id;
  const removable = removing || (exportState.kind === "done" && !celebrating);
  const confirm = exportState.kind === "done" ? exportState.confirm : undefined;
  const deckLocked = deckSaving || busy || confirm != null;

  const loadDecks = () => {
    setDeckLoadFailed(false);
    void GatenAnki.decks()
      .then((list) => setDecks(list))
      .catch(() => setDeckLoadFailed(true));
  };

  const toggleDeckList = () => {
    if (deckLocked) return;
    const next = !deckOpen;
    setDeckOpen(next);
    if (next && decks === null) loadDecks();
  };

  const chooseDeck = async (deckName: string) => {
    setDeckOpen(false);
    if (deckLocked || deckName === anki.ankiSettings.deckName) return;
    setDeckSaving(true);
    setDeckError(null);
    try {
      const refused = await GatenAnki.savePreferences({...anki.ankiSettings, deckName});
      if (refused) {
        setDeckError("Anki didn't accept that deck.");
        return;
      }
      await anki.refreshAnkiStatus();
      await anki.prepareExport(entry, exportContext);
    } catch {
      setDeckError("Could not save the deck.");
    } finally {
      setDeckSaving(false);
    }
  };

  return (
    <View style={styles.ankiBlock}>
      <PressableScale
        accessibilityRole="button"
        accessibilityLabel={`Anki deck: ${anki.ankiSettings.deckName}`}
        disabled={deckLocked}
        onPress={toggleDeckList}
        style={styles.deckRow}
      >
        <Icon name="library_books" size={16} color={colors.onSurfaceVariant} />
        <Text style={[styles.deckLabel, {color: colors.onSurfaceVariant}]}>Deck</Text>
        <Text numberOfLines={1} style={[styles.deckName, {color: colors.onSurface}]}>
          {anki.ankiSettings.deckName}
        </Text>
        <DisclosureChevron expanded={deckOpen} size={15} color={colors.onSurfaceVariant} />
      </PressableScale>
      <Collapsible expanded={deckOpen}>
        <ScrollView
          style={styles.deckList}
          nestedScrollEnabled
          showsVerticalScrollIndicator={false}
        >
          {deckLoadFailed ? (
            <Pressable onPress={loadDecks} style={styles.deckOption}>
              <Text style={[typeScale.bodySmall, {color: colors.error}]}>
                Could not read Anki decks. Tap to retry.
              </Text>
            </Pressable>
          ) : decks === null ? (
            <LoadingLine text="Reading decks" size="small" style={styles.deckNote} />
          ) : (
            decks.map((deck) => (
              <Pressable
                key={deck.id}
                disabled={deckLocked}
                onPress={() => void chooseDeck(deck.name)}
                style={styles.deckOption}
              >
                <Text numberOfLines={1} style={[typeScale.bodySmall, {color: colors.onSurface, flex: 1}]}>
                  {deck.name}
                </Text>
                {deck.name === anki.ankiSettings.deckName && (
                  <Icon name="check" size={15} color={colors.primary} />
                )}
              </Pressable>
            ))
          )}
        </ScrollView>
      </Collapsible>

      {confirm != null ? (
        <View onLayout={onInlineConfirmLayout}>
          <RemoveFromAnkiConfirm
            inline
            plan={confirm}
            onCancel={() => anki.cancelRemoval(entry.id)}
            onConfirm={() => void anki.confirmRemoval(entry, exportContext)}
          />
        </View>
      ) : removable ? (
        <Button
          key="remove"
          fullWidth
          variant="destructive"
          disabled={removing || deckSaving}
          surfaceWhileDisabled={removing}
          label={removing ? undefined : "Remove from Anki"}
          leading={(ink) =>
            removing ? <BusySpinner size={16} color={ink} /> : <Icon name="delete" size={16} color={ink} />
          }
          onPress={() => void anki.requestRemoval(entry, exportContext)}
        />
      ) : enabled && !busy && !celebrating ? (
        <View style={styles.ankiActionRow}>
          <Button
            key="customize"
            variant="outlined"
            disabled={deckSaving}
            label="Customize"
            onPress={onOpenCustomizer}
          />
          <Button
            key="add"
            style={styles.addFlex}
            disabled={deckSaving}
            label="Add to Anki"
            pressScale={{
              from: colors.actionPrimary,
              to: heldTone(colors.actionPrimary, colors.onActionPrimary),
            }}
            leading={<Icon name="add" size={16} color={colors.onActionPrimary} />}
            onPress={() => void anki.addToAnki(entry, exportContext)}
          />
        </View>
      ) : (
        <Button
          key="add"
          fullWidth
          disabled={!enabled || deckSaving}
          label={busy ? undefined : celebrating ? "Added ✓" : "Add to Anki"}
          pressScale={{
            from: colors.actionPrimary,
            to: heldTone(colors.actionPrimary, colors.onActionPrimary),
          }}
          leading={
            busy ? (
              <BusySpinner size={16} color={colors.onActionPrimary} />
            ) : enabled ? (
              <Icon name="add" size={16} color={colors.onActionPrimary} />
            ) : null
          }
          onPress={() => void anki.addToAnki(entry, exportContext)}
        />
      )}

      {deckError !== null && (
        <Text style={[typeScale.bodySmall, {color: colors.error}]}>{deckError}</Text>
      )}
      {exportState.kind === "failed" && (
        <Text style={[typeScale.bodySmall, {color: colors.error}]}>{exportState.message}</Text>
      )}
      {exportState.kind === "done" && exportState.removeError != null && (
        <Text style={[typeScale.bodySmall, {color: colors.error}]}>{exportState.removeError}</Text>
      )}
    </View>
  );
}

/** Wraps the root in the providers the Home tab already assumes. */
export function LookupSheetApp(props: Record<string, unknown> = {}) {
  const [searchStore] = useState(() => store.createSearchStore());
  return (
    <GestureHandlerRootView style={styles.flex}>
      <SafeAreaProvider>
        <ThemeProvider>
          <store.SearchStoreContext.Provider value={searchStore}>
            <LookupSheetRoot initialProps={props} />
          </store.SearchStoreContext.Provider>
        </ThemeProvider>
      </SafeAreaProvider>
    </GestureHandlerRootView>
  );
}

const styles = StyleSheet.create({
  flex: {flex: 1},
  backdrop: {flex: 1, justifyContent: "flex-end", alignItems: "center"},
  panel: {
    width: "100%",
    borderRadius: 0,
    borderWidth: 1,
    overflow: "hidden",
  },
  entryScroll: {flexGrow: 0, flexShrink: 1},
  entryContent: {
    paddingHorizontal: 14,
    paddingTop: 10,
    paddingBottom: 12,
  },
  headerRow: {
    flexDirection: "row",
    alignItems: "flex-start",
    gap: 8,
    paddingBottom: 8,
    borderBottomWidth: 1,
  },
  headerText: {flex: 1, minWidth: 0},
  headwordLine: {
    flexDirection: "row",
    flexWrap: "wrap",
    alignItems: "baseline",
    columnGap: 8,
    rowGap: 2,
  },
  headword: {
    fontSize: 22,
    lineHeight: 28,
    fontWeight: "600",
  },
  reading: {
    fontSize: 13,
    lineHeight: 18,
  },
  metaLine: {
    fontSize: 11,
    lineHeight: 15,
    marginTop: 2,
  },
  closeBtn: {
    width: 30,
    height: 30,
    alignItems: "center",
    justifyContent: "center",
    borderRadius: 0,
  },
  meaningsBlock: {
    paddingVertical: 6,
    borderBottomWidth: 1,
  },
  senseRow: {
    flexDirection: "row",
    alignItems: "baseline",
    gap: 8,
    paddingVertical: 5,
  },
  senseNum: {
    minWidth: 14,
    fontSize: 11,
    lineHeight: 17,
    fontVariant: ["tabular-nums"],
  },
  senseText: {
    flex: 1,
    minWidth: 0,
    fontSize: 14,
    lineHeight: 19,
  },
  senseLead: {
    fontSize: 14,
    lineHeight: 19,
    fontWeight: "600",
  },
  senseRest: {
    fontSize: 13,
    lineHeight: 19,
    fontWeight: "400",
  },
  senseBody: {
    fontSize: 13,
    lineHeight: 18,
    paddingVertical: 4,
  },
  moreToggle: {
    paddingTop: 4,
    paddingBottom: 2,
  },
  moreToggleText: {
    fontSize: 12,
    lineHeight: 16,
    fontWeight: "500",
  },
  ankiBlock: {
    paddingTop: 8,
    gap: 6,
  },
  deckRow: {
    minHeight: 32,
    flexDirection: "row",
    alignItems: "center",
    gap: 6,
  },
  deckLabel: {
    fontSize: 12,
    lineHeight: 16,
  },
  deckName: {
    fontSize: 12,
    lineHeight: 16,
    fontWeight: "500",
    flex: 1,
    textAlign: "right",
  },
  deckList: {maxHeight: 140},
  deckOption: {
    minHeight: 34,
    flexDirection: "row",
    alignItems: "center",
    gap: 8,
    paddingHorizontal: 6,
  },
  deckNote: {paddingVertical: 4, paddingHorizontal: 6},
  ankiActionRow: {
    flexDirection: "row",
    gap: 8,
  },
  addFlex: {flex: 1},
  disclosureBlock: {
    marginTop: 8,
    paddingTop: 6,
    borderTopWidth: 1,
  },
  disclosureHeader: {
    minHeight: 28,
    flexDirection: "row",
    alignItems: "center",
    justifyContent: "space-between",
  },
  disclosureLabel: {
    fontSize: 12,
    lineHeight: 16,
    fontWeight: "500",
  },
  disclosureBody: {
    fontSize: 13,
    lineHeight: 18,
    paddingTop: 4,
  },
  examplesInner: {paddingTop: 2},
  kanjiWrap: {
    marginTop: 8,
    paddingTop: 4,
    borderTopWidth: 1,
  },
  emptyCompact: {
    flexDirection: "row",
    alignItems: "center",
    gap: 8,
    paddingHorizontal: 14,
    paddingVertical: 10,
  },
});
