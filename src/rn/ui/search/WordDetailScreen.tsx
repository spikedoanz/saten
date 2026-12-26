/**
 * Saten
 * Copyright (C) 2026 Anurag Raut
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

/**
 * A focused dictionary entry with expandable spellings, ending in the Anki action as the content's
 * own last item — reached by scrolling the entry it belongs to, never a bar pinned to the screen's
 * bottom (the lookup sheet reads the same way). The entry is resolved by id from the shared search
 * store so a restored route never carries stale result data.
 */
import React, {useCallback, useMemo, useRef, useState} from "react";
import {
  ScrollView,
  StyleSheet,
  Text,
  View,
  useWindowDimensions,
} from "react-native";
import {useSafeAreaInsets} from "react-native-safe-area-context";
import {useFocusEffect} from "@react-navigation/native";
import {Button, Icon, distinctIdeographs} from "../components";
import {Collapsible, DisclosureChevron} from "../Collapsible";
import {ExampleSentencesBody, useExampleSentences} from "../reference/ReferenceExamples";
import {KanjiPillList, VocabularyPillList} from "../reference/KanjiPillList";
import {MeaningSection} from "../reference/ReferenceSenses";
import {PressableScale, heldTone} from "../PressableScale";
import {ScreenHeader} from "../ScreenHeader";
import {kanjiReferenceLabel, showKanjiStrip, useKanjiReferenceSource} from "../kanjiReference";
import {useTheme} from "../theme";
import {CONTENT_COLUMN, contentInsetFor, spacing, typeScale} from "../tokens";
import {displayHeadword, type SearchResult} from "../../native/SatenDict";
import {BusySpinner, LoadingLine} from "../review/review-ui";
import * as SatenAnki from "../../native/SatenAnki";
import type {AnkiDeckResult} from "../../native/SatenAnki";
import * as SatenDict from "../../native/SatenDict";
import * as SatenWaniKani from "../../native/SatenWaniKani";
import {hitFor, useSearchState} from "./searchStore";
import {SEARCHING_NOTICE_TITLE, SearchNotice} from "./SearchScreen";
import {ProgressLine} from "../wanikani/LookupProgressMark";
import {lookupRequests, requestKey} from "../wanikani/lookupProgressModel";
import {useLookupProgress} from "../wanikani/useLookupProgress";
import {useWaniKaniVocabulary} from "../wanikani/useWaniKaniVocabulary";
import {RemoveFromAnkiConfirm} from "./RemoveFromAnkiConfirm";
import {AnkiCardCustomizer, type AnkiCardSentenceContext} from "./AnkiCardCustomizer";
import {useAnkiExport, type AnkiExport, type ExportContext, type ExportState} from "./useAnkiExport";
import {LookupCountLine} from "./LookupRows";
import type {WordOrigin} from "../navigation";

export interface SearchWordScreenProps {
  entryId: number;
  /**
   * Where the reader opened the word from. Only "search" — a search result — counts as a lookup;
   * a word reopened from Home's "Looked up often" or the recent list, or with no origin, does not.
   */
  origin?: WordOrigin;
  onBack: () => void;
  onOpenKanji: (character: string) => void;
  onOpenVocabulary: (word: string) => void;
}

export function SearchWordScreen({
  entryId,
  origin,
  onBack,
  onOpenKanji,
  onOpenVocabulary,
}: SearchWordScreenProps) {
  const {colors} = useTheme();
  const insets = useSafeAreaInsets();
  const {width} = useWindowDimensions();
  const inset = contentInsetFor(width);
  const state = useSearchState();
  const hit = useMemo(() => hitFor(entryId), [state.hits, entryId]);
  const anki = useAnkiExport();
  const exportState = anki.exportFor(entryId);
  // AddToAnkiBar draws nothing unless AnkiDroid is ready, and the in-flow case must not double its gap.
  const ankiBarPresent = anki.ankiStatus === "ready";
  const recordedEntryId = useRef<number | null>(null);
  const countedEntryId = useRef<number | null>(null);
  // How often this word was looked up in 30 days, read after this visit's own lookup is counted.
  const [lookupCount, setLookupCount] = useState<{entryId: number; count: number} | null>(null);
  // The WaniKani kanji section is only there when WaniKani can answer for it, so the token's
  // presence is read here rather than assumed. It is stored or forgotten on the WaniKani settings
  // page, which this screen returns from, so reading on arrival covers every way it changes.
  const [wanikaniConfigured, setWanikaniConfigured] = useState(false);
  // Which reference a tap opens. RTK needs no account, so its tiles show even when no token is
  // stored; WaniKani's still need one, exactly as before.
  const kanjiReference = useKanjiReferenceSource();

  // Save a lookup and refresh Anki's duplicate state whenever the reader returns to this entry.
  useFocusEffect(
    useCallback(() => {
      let cancelled = false;
      void SatenWaniKani.isConfigured().then((configured) => {
        if (!cancelled) setWanikaniConfigured(configured);
      });
      const entry = hitFor(entryId);
      if (entry) {
        if (recordedEntryId.current !== entry.id) {
          recordedEntryId.current = entry.id;
          void SatenDict.rememberLookup(entry).catch((error: unknown) => {
            recordedEntryId.current = null;
            console.warn("Could not save the recent word lookup", error);
          });
        }
        const readCount = () => {
          void SatenDict.lookupCount(entry.id)
            .then((count) => {
              if (!cancelled) setLookupCount({entryId: entry.id, count});
            })
            .catch((error: unknown) => console.warn("Could not read the lookup count", error));
        };
        if (origin === "search" && countedEntryId.current !== entry.id) {
          countedEntryId.current = entry.id;
          void SatenDict.recordLookup(entry, "search")
            .catch((error: unknown) => {
              countedEntryId.current = null;
              console.warn("Could not count the word lookup", error);
            })
            .finally(readCount);
        } else {
          readCount();
        }
        void anki.prepareExport(entry);
      }
      return () => {
        cancelled = true;
      };
    }, [entryId, origin]),
  );

  if (!hit) {
    return (
      <View style={[styles.root, {backgroundColor: colors.background}]}>
        <WordAppBar onBack={onBack} />
        {/* The notice draws no inset of its own and does not scroll, so this scroller carries the
            screen inset — the same one the entry's own content uses — and keeps a long failure
            message reachable. */}
        <ScrollView
          showsVerticalScrollIndicator={false}
          showsHorizontalScrollIndicator={false}
          style={styles.body}
          contentContainerStyle={[styles.scrollContent, {paddingHorizontal: inset}]}
        >
          {state.status === "searching" ? (
            <SearchNotice spin title={SEARCHING_NOTICE_TITLE} />
          ) : (
            <SearchNotice
              title="This entry is no longer in the results"
              body="The search was run again and no longer has it. Go back for the results you have."
            />
          )}
        </ScrollView>
      </View>
    );
  }

  return (
    <View style={[styles.root, {backgroundColor: colors.background}]}>
      <WordAppBar onBack={onBack} />
      <ScrollView
        showsVerticalScrollIndicator={false}
        showsHorizontalScrollIndicator={false}
        style={styles.body}
        contentContainerStyle={[
          styles.scrollContent,
          // The in-flow bar supplies the last gap when it draws; when AnkiDroid is not connected it
          // draws nothing, so the scroller pads for the screen edge itself.
          {paddingHorizontal: inset, paddingBottom: ankiBarPresent ? 0 : insets.bottom + spacing.xl},
        ]}
      >
        <HeadwordSection
          hit={hit}
          lookupCount={lookupCount?.entryId === hit.id ? lookupCount.count : null}
        />
        <MeaningSection key={hit.id} glosses={hit.glosses} partsOfSpeech={hit.pos} />
        <OtherSpellingsRow primary={displayHeadword(hit)} spellings={hit.kanji} />
        {showKanjiStrip(kanjiReference, wanikaniConfigured) && (
          <WordKanjiSection
            label={kanjiReferenceLabel(kanjiReference)}
            characters={distinctIdeographs(displayHeadword(hit))}
            vocabularyWord={displayHeadword(hit)}
            vocabularyReloadKey={wanikaniConfigured ? 1 : 0}
            onOpenKanji={onOpenKanji}
            onOpenVocabulary={onOpenVocabulary}
          />
        )}
        <ExampleSentencesSection term={displayHeadword(hit)} />
        {/* The Anki action ends the entry's content, so the reader scrolls to it with the entry it
            belongs to, drawn as the entry's own last section: its rule, row and action share the
            section grid the sections above it use. */}
        <AddToAnkiBar entry={hit} anki={anki} exportState={exportState} />
      </ScrollView>
    </View>
  );
}

function WordAppBar({onBack}: {onBack: () => void}) {
  const insets = useSafeAreaInsets();
  return (
    <View style={{paddingTop: insets.top}}>
      <ScreenHeader title="Word details" onBack={onBack} bordered />
    </View>
  );
}

export function HeadwordSection({
  hit,
  lookupCount,
}: {
  hit: SearchResult;
  /** Lookups of this word in 30 days, drawn as the tally line from the second one on. */
  lookupCount?: number | null;
}) {
  const {colors} = useTheme();
  const headword = displayHeadword(hit);
  const readings = hit.kana.filter((reading) => reading !== headword);
  // Where the headword stands on the connected WaniKani account, from the device's local copy: the
  // first frame has no mark, and a kana-only or unmatched word never gets one.
  const requests = useMemo(() => lookupRequests(headword), [headword]);
  const progress = useLookupProgress(requests);
  const headwordProgress = progress.items.get(requestKey({kind: "word", text: headword}))?.progress;
  const posSummary = hit.pos[0]
    ? compactPartOfSpeech(hit.pos[0]).split(" / ")[0].replace(/s$/i, "")
    : null;

  return (
    <View style={[styles.headwordSection, {borderBottomColor: colors.outlineVariant}]}>
      {/* The headword is the page's anchor: the same role the Anki answer and the lookup sheet's
          entry wear, so a word does not change size as the reader moves between them. */}
      <Text style={[typeScale.displayMedium, {color: colors.onSurface}]}>{headword}</Text>
      {headwordProgress != null && <ProgressLine progress={headwordProgress} />}
      {readings.length > 0 && (
        <Text
          style={[typeScale.readingLine, {color: colors.onSurfaceVariant, marginTop: spacing.s}]}
        >
          {readings.join("・")}
        </Text>
      )}
      {(hit.common || posSummary) && (
        <Text style={[styles.metadata, {color: colors.onSurfaceVariant}]}>
          {hit.common ? "Common" : null}
          {hit.common && posSummary ? " · " : null}
          {posSummary && <Text style={{color: colors.primary}}>{posSummary}</Text>}
        </Text>
      )}
      <LookupCountLine count={lookupCount} />
    </View>
  );
}

function compactPartOfSpeech(label: string): string {
  const shortLabel = label.split("(")[0].trim();
  return /^expressions?$/i.test(shortLabel) ? "Expression / phrase" : shortLabel;
}

export function OtherSpellingsRow({primary, spellings}: {primary: string; spellings: string[]}) {
  const {colors} = useTheme();
  const [expanded, setExpanded] = useState(false);
  const alternatives = [...new Set(spellings.filter((spelling) => spelling !== primary))];
  if (alternatives.length === 0) return null;

  return (
    <PressableScale
      accessibilityRole="button"
      accessibilityLabel={`Other spellings, ${alternatives.length} variants`}
      accessibilityHint={expanded ? "Collapse other spellings" : "Expand other spellings"}
      accessibilityState={{expanded}}
      onPress={() => setExpanded((value) => !value)}
      style={[styles.spellingsRow, {borderBottomColor: colors.outlineVariant}]}
    >
      <View style={styles.detailRowContent}>
        <Text style={[typeScale.labelLarge, styles.detailLabel, {color: colors.onSurface}]}>
          Other spellings
        </Text>
        <View style={styles.spellingsSummary}>
          <Text style={[typeScale.labelLarge, {color: colors.onSurface}]}>
            {alternatives.length} {alternatives.length === 1 ? "variant" : "variants"}
          </Text>
          <DisclosureChevron expanded={expanded} size={20} color={colors.onSurfaceVariant} />
        </View>
      </View>
      {/* One row per spelling: a list the eye can count, not variants strung together with a dot. */}
      <Collapsible expanded={expanded}>
        <View style={styles.alternatives}>
          {alternatives.map((spelling, index) => (
            <View
              key={spelling}
              style={[
                styles.alternativeRow,
                index > 0
                  ? {borderTopWidth: 1, borderTopColor: colors.outlineVariant}
                  : null,
              ]}
            >
              <Text style={[typeScale.bodyMedium, {color: colors.onSurface}]}>{spelling}</Text>
            </View>
          ))}
        </View>
      </Collapsible>
    </PressableScale>
  );
}

export function WordKanjiSection({
  characters,
  label = "WaniKani kanji",
  vocabularyWord = null,
  vocabularyReloadKey = 0,
  onOpenKanji,
  onOpenVocabulary,
  flat = false,
}: {
  characters: string[];
  /** The selected reference's name: WaniKani's kanji, or Remembering the Kanji. */
  label?: string;
  /** The word whose WaniKani vocabulary row is drawn above the kanji. */
  vocabularyWord?: string | null;
  vocabularyReloadKey?: number;
  onOpenKanji: (character: string) => void;
  onOpenVocabulary: (word: string) => void;
  /** The hosted tree already paints the surface: the tiles keep their size but drop their box. */
  flat?: boolean;
}) {
  const {colors} = useTheme();
  const vocabulary = useWaniKaniVocabulary(vocabularyWord, vocabularyReloadKey);
  if (characters.length === 0 && vocabulary == null) return null;

  return (
    <View style={[styles.kanjiSection, {borderBottomColor: colors.outlineVariant}]}>
      {vocabulary != null && (
        <View>
          <View style={styles.kanjiHeading}>
            <Text
              accessibilityRole="header"
              style={[typeScale.titleSmall, {color: colors.onSurface}]}
            >
              WaniKani vocabulary
            </Text>
          </View>
          <View style={styles.kanjiTiles}>
            <VocabularyPillList
              word={vocabulary.characters}
              meaning={vocabulary.primaryMeaning}
              flat={flat}
              onSelect={onOpenVocabulary}
            />
          </View>
        </View>
      )}
      {characters.length > 0 && (
        <View style={vocabulary != null ? styles.referenceGroupSpaced : undefined}>
          <View style={styles.kanjiHeading}>
            <Text
              accessibilityRole="header"
              style={[typeScale.titleSmall, {color: colors.onSurface}]}
            >
              {label}
            </Text>
            <Text style={[typeScale.bodySmall, {color: colors.onSurfaceVariant}]}>
              {characters.length} {characters.length === 1 ? "character" : "characters"}
            </Text>
          </View>
          <View style={styles.kanjiTiles}>
            <KanjiPillList characters={characters} flat={flat} onSelect={onOpenKanji} />
          </View>
        </View>
      )}
    </View>
  );
}

/**
 * The bundled Tanaka Corpus's sentences for `term`, shortest first — read from the on-device
 * corpus, never the network. The word detail page and the lookup sheet's entry both render this,
 * so the overlay offers the same detail as the full page.
 */
export function ExampleSentencesSection({term}: {term: string}) {
  const {colors} = useTheme();
  const {examples, failed} = useExampleSentences(term);

  return (
    <View style={[styles.examplesSection, {borderBottomColor: colors.outlineVariant}]}>
      <Text accessibilityRole="header" style={[typeScale.titleSmall, {color: colors.onSurface}]}>
        Example sentences
      </Text>
      <ExampleSentencesBody
        examples={examples}
        failed={failed}
        failedMessage="Could not read example sentences. Reopen the word to try again."
      />
    </View>
  );
}

/** Renders the export deck picker and the Add or Remove action, preserving export and deck-save states. */
export function AddToAnkiBar({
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
  onOpenCustomizer?: () => void;
  onInlineConfirmLayout?: () => void;
}) {
  const {colors} = useTheme();
  const insets = useSafeAreaInsets();
  const {fontScale} = useWindowDimensions();
  const [deckOpen, setDeckOpen] = useState(false);
  const [decks, setDecks] = useState<AnkiDeckResult[] | null>(null);
  const [deckLoadFailed, setDeckLoadFailed] = useState(false);
  const [deckSaving, setDeckSaving] = useState(false);
  const [deckError, setDeckError] = useState<string | null>(null);
  const [customizerOpen, setCustomizerOpen] = useState(false);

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
  const capturedSentence = sentenceContext?.sentence?.trim() ?? "";

  const removing = exportState.kind === "removing";
  const busy = exportState.kind === "checking" || exportState.kind === "busy" || removing;
  const enabled = exportState.kind === "idle" || exportState.kind === "failed";
  const celebrating = anki.celebrating === entry.id;
  const removable = removing || (exportState.kind === "done" && !celebrating);
  const confirm = exportState.kind === "done" ? exportState.confirm : undefined;
  const inline = onInlineConfirmLayout != null;
  const deckLocked = deckSaving || busy || confirm != null;
  const stackedActions = fontScale >= 1.4;

  /**
   * Read AnkiDroid's decks. A failure is reported and leaves the list unread, so the next open
   * reads again instead of showing an empty collection.
   */
  const loadDecks = () => {
    setDeckLoadFailed(false);
    void SatenAnki.decks()
      .then((list) => setDecks(list))
      .catch(() => setDeckLoadFailed(true));
  };

  /** Open or close the deck list, reading AnkiDroid's decks the first time it is opened. */
  const toggleDeckList = () => {
    if (deckLocked) return;
    const next = !deckOpen;
    setDeckOpen(next);
    if (next && decks === null) {
      loadDecks();
    }
  };

  /**
   * Move the export destination: everything but the deck name is kept, and the button is re-judged
   * against the new deck — `prepareExport` re-reads the saved configuration — so a word already in
   * that deck says so before Add is offered again. Add is held while the write is in flight, so a
   * tap can never export into the deck the reader is leaving.
   */
  const chooseDeck = async (deckName: string) => {
    setDeckOpen(false);
    if (deckLocked || deckName === anki.ankiSettings.deckName) return;
    setDeckSaving(true);
    setDeckError(null);
    try {
      const refused = await SatenAnki.savePreferences({...anki.ankiSettings, deckName});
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
    // The entry's last section. It draws no rule of its own: the section above always ends on one
    // (Meaning is unconditional), and the deck row keeps the page's detail-row height and padding,
    // so it sits on the same rhythm as the rows above it. The 24 dp under the action, above the
    // bottom inset, keep the button off the screen's edge.
    <View style={{paddingBottom: insets.bottom + spacing.xl}}>
      {/* The callers already inset this content: Word details pads its scroller by the page inset,
          and the lookup sheet's entry content carries the same inset inside its capped panel. The
          section adds no horizontal padding of its own, so its rule, rows and action share the one
          page grid. */}
      <View style={styles.ankiContent}>
        {/* The row and its list are one group: the list discloses the row, so the section's gap
            belongs between the group and the action, not on both sides of a collapsed list. */}
        <View>
          <PressableScale
            accessibilityRole="button"
            accessibilityLabel={`Anki deck: ${anki.ankiSettings.deckName}`}
            accessibilityHint="Changes the deck new cards are added to"
            accessibilityState={{expanded: deckOpen, disabled: deckLocked}}
            disabled={deckLocked}
            onPress={toggleDeckList}
            style={styles.deckRow}
          >
            <Icon name="library_books" size={20} color={colors.onSurfaceVariant} />
            <Text style={[typeScale.bodyMedium, styles.deckLabel, {color: colors.onSurfaceVariant}]}>
              Deck
            </Text>
            <View style={styles.deckValue}>
              <Text style={[typeScale.labelLarge, styles.deckName, {color: colors.onSurface}]}>
                {anki.ankiSettings.deckName}
              </Text>
              {/* 16 dp, the label's own size: at 20 the glyph read taller than the deck name it
                  discloses. The row keeps its 48 dp target — only the glyph is smaller. */}
              <DisclosureChevron expanded={deckOpen} size={16} color={colors.onSurfaceVariant} />
            </View>
          </PressableScale>
          {/* Measured while clipped and animated open and closed, the way the entry's own
              disclosures are, so the section grows instead of jumping; collapsed it takes no touches
              and stays out of the accessibility tree. Bounded, so a collection with many decks
              cannot push the action out of the sheet. */}
          <Collapsible expanded={deckOpen}>
            <ScrollView
              style={styles.deckList}
              contentContainerStyle={styles.deckListContent}
              // This list can sit inside the entry's own scroller (the lookup sheet's section is the
              // content's last item in both orientations). Android needs nested scrolling enabled on
              // the inner list or it swallows the drag over the list and the entry never scrolls.
              // Inert where the list is not nested, which is Home.
              nestedScrollEnabled
              showsVerticalScrollIndicator={false}
              showsHorizontalScrollIndicator={false}
            >
              {deckLoadFailed ? (
                <PressableScale
                  accessibilityRole="button"
                  accessibilityLabel="Retry loading Anki decks"
                  onPress={loadDecks}
                  style={styles.deckOption}
                >
                  <Text style={[typeScale.bodyMedium, styles.deckOptionName, {color: colors.error}]}>
                    Could not read Anki decks. Try again.
                  </Text>
                </PressableScale>
              ) : decks === null ? (
                <LoadingLine text="Reading Anki decks" size="medium" style={styles.deckNote} />
              ) : decks.length === 0 ? (
                <Text
                  style={[typeScale.bodyMedium, styles.deckNote, {color: colors.onSurfaceVariant}]}
                >
                  Anki has no decks to choose from.
                </Text>
              ) : (
                decks.map((deck) => (
                  <PressableScale
                    key={deck.id}
                    accessibilityRole="button"
                    accessibilityState={{
                      selected: deck.name === anki.ankiSettings.deckName,
                      disabled: deckLocked,
                    }}
                    disabled={deckLocked}
                    onPress={() => void chooseDeck(deck.name)}
                    style={styles.deckOption}
                  >
                    <Text
                      numberOfLines={1}
                      style={[
                        typeScale.bodyMedium,
                        styles.deckOptionName,
                        {color: colors.onSurface},
                      ]}
                    >
                      {deck.name}
                    </Text>
                    {deck.name === anki.ankiSettings.deckName && (
                      <Icon name="check" size={18} color={colors.primary} />
                    )}
                  </PressableScale>
                ))
              )}
            </ScrollView>
          </Collapsible>
        </View>
        {capturedSentence.length > 0 && (
          <Text
            numberOfLines={1}
            ellipsizeMode="tail"
            style={[typeScale.bodySmall, styles.capturedSentence, {color: colors.onSurfaceVariant}]}
          >
            {capturedSentence}
          </Text>
        )}
        {confirm != null && inline ? (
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
            accessibilityLabel={removing ? "Contacting Anki" : "Remove from Anki"}
            accessibilityHint="Asks before deleting the card and its review history"
            leading={(ink) =>
              removing ? <BusySpinner size={20} color={ink} /> : <Icon name="delete" size={18} color={ink} />
            }
            onPress={() => void anki.requestRemoval(entry, exportContext)}
          />
        ) : enabled && !busy && !celebrating ? (
          <View style={{flexDirection: stackedActions ? "column" : "row", gap: spacing.s}}>
            <Button
              key="customize"
              variant="outlined"
              fullWidth={stackedActions}
              disabled={deckSaving}
              label="Customize"
              onPress={() => {
                if (onOpenCustomizer) onOpenCustomizer();
                else setCustomizerOpen(true);
              }}
            />
            <Button
              key="add"
              fullWidth={stackedActions}
              style={stackedActions ? undefined : styles.addFlex}
              disabled={deckSaving}
              label="Add to Anki"
              pressScale={{
                from: colors.actionPrimary,
                to: heldTone(colors.actionPrimary, colors.onActionPrimary),
              }}
              leading={<Icon name="add" size={18} color={colors.onActionPrimary} />}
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
              <BusySpinner size={20} color={colors.onActionPrimary} />
            ) : enabled ? (
              <Icon name="add" size={18} color={colors.onActionPrimary} />
            ) : null
          }
          onPress={() => void anki.addToAnki(entry, exportContext)}
        />
        )}
        {confirm != null && !inline && (
          <RemoveFromAnkiConfirm
            plan={confirm}
            onCancel={() => anki.cancelRemoval(entry.id)}
            onConfirm={() => void anki.confirmRemoval(entry, exportContext)}
          />
        )}
        {!onOpenCustomizer && (
          <AnkiCardCustomizer
            visible={customizerOpen}
            entry={entry}
            ankiSettings={anki.ankiSettings}
            sentenceContext={sentenceContext}
            onClose={() => setCustomizerOpen(false)}
            onAdd={(overrides) => {
              setCustomizerOpen(false);
              void anki.addToAnki(entry, overrides);
            }}
          />
        )}
        {deckError !== null && (
          <Text style={[typeScale.bodyMedium, {color: colors.error}]}>{deckError}</Text>
        )}
        {exportState.kind === "failed" && (
          <Text style={[typeScale.bodyMedium, {color: colors.error}]}>{exportState.message}</Text>
        )}
        {exportState.kind === "done" && exportState.removeError != null && (
          <Text style={[typeScale.bodyMedium, {color: colors.error}]}>{exportState.removeError}</Text>
        )}
      </View>
    </View>
  );
}

const styles = StyleSheet.create({
  root: {flex: 1},
  body: {flex: 1},
  scrollContent: {...CONTENT_COLUMN, paddingTop: spacing.xl, paddingBottom: spacing.xl},
  headwordSection: {paddingBottom: spacing.l, borderBottomWidth: 1},
  metadata: {...typeScale.bodyMedium, marginTop: spacing.m},
  detailLabel: {flex: 1},
  spellingsRow: {borderBottomWidth: 1},
  detailRowContent: {
    minHeight: 58,
    paddingVertical: spacing.l,
    flexDirection: "row",
    alignItems: "center",
    gap: spacing.m,
  },
  spellingsSummary: {flexDirection: "row", alignItems: "center", gap: spacing.xs},
  alternatives: {paddingBottom: spacing.l},
  alternativeRow: {minHeight: 40, justifyContent: "center", paddingVertical: spacing.s},
  // Ends on the section rule like the sections above, so the entry's last boundary is drawn once by
  // whichever section is last.
  kanjiSection: {paddingVertical: spacing.l, borderBottomWidth: 1},
  referenceGroupSpaced: {marginTop: spacing.l},
  kanjiHeading: {flexDirection: "row", flexWrap: "wrap", alignItems: "center", justifyContent: "space-between", gap: spacing.s},
  kanjiTiles: {marginTop: spacing.m},
  examplesSection: {paddingVertical: spacing.l, borderBottomWidth: 1},
  // The section's own rhythm is the detail rows' (`detailRowContent`): the same 58 dp box with the
  // same vertical padding, so the deck row does not carry air the rows above it do not.
  ankiContent: {...CONTENT_COLUMN, gap: spacing.s},
  deckRow: {minHeight: 58, paddingVertical: spacing.l, flexDirection: "row", alignItems: "center", justifyContent: "space-between", gap: spacing.m},
  deckLabel: {flex: 1},
  deckValue: {flexDirection: "row", alignItems: "center", gap: spacing.xs, flexShrink: 1},
  deckName: {flexShrink: 1, textAlign: "right"},
  deckList: {maxHeight: 216},
  deckListContent: {paddingVertical: spacing.xs},
  deckOption: {
    minHeight: 48,
    flexDirection: "row",
    alignItems: "center",
    justifyContent: "space-between",
    gap: spacing.m,
    paddingHorizontal: spacing.s,
  },
  deckOptionName: {flexShrink: 1},
  deckNote: {paddingVertical: spacing.s, paddingHorizontal: spacing.s},
  capturedSentence: {paddingBottom: spacing.xs},
  addFlex: {flex: 1},
});
