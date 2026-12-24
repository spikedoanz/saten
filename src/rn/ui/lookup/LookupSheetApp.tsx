/**
 * Gaten
 * Copyright (C) 2026 Anurag Raut
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

/**
 * The React Native root of the lookup sheet, mounted inside the native accessibility overlay.
 *
 * The overlay owns the window, the frozen capture, OCR and selection. Everything inside the sheet —
 * the word tabs, the entry detail, the WaniKani kanji pages, the shared dictionary search, the
 * empty states and the Anki footer — is this app's own RN UI, reusing the same components and store
 * the Home tab uses. Native hands over the resolved entries in the state payload, so the sheet never
 * re-searches a surface or guesses which entry the reader meant.
 *
 * The panel slides on the UI thread (Reanimated) and is reduced-motion safe. `pointerEvents` on the
 * transparent backdrop is `box-none` so the lasso/selection underneath the sheet is never blocked.
 */
import React, {useCallback, useEffect, useMemo, useRef, useState, useSyncExternalStore} from "react";
import {
  BackHandler,
  Dimensions,
  FlatList,
  KeyboardAvoidingView,
  type GestureResponderEvent,
  type LayoutRectangle,
  Pressable,
  ScrollView,
  StyleSheet,
  Text,
  TextInput,
  View,
} from "react-native";
import {GestureHandlerRootView} from "react-native-gesture-handler";
import Animated, {
  Easing,
  FadeIn,
  FadeOut,
  SlideInDown,
  SlideOutDown,
  useAnimatedStyle,
  useReducedMotion,
  useSharedValue,
  withTiming,
} from "react-native-reanimated";
import {SafeAreaProvider, useSafeAreaInsets} from "react-native-safe-area-context";
import {IconButton} from "../components";
import {PressableScale} from "../PressableScale";
import {useTheme, ThemeProvider} from "../theme";
import {MAX_CONTENT_WIDTH, shape, spacing, typeScale} from "../tokens";
import {
  SEARCH_LIST_CONTENT,
  SearchField,
  SearchIdlePrompt,
  SearchRowItem,
  searchRowKey,
  SearchRowSeparator,
  searchRows,
  type SearchRow,
} from "../search/searchParts";
import {SEARCHING_NOTICE_TITLE, SearchNotice} from "../search/SearchScreen";
import {
  AddToAnkiBar,
  ExampleSentencesSection,
  HeadwordSection,
  OtherSpellingsRow,
  WordKanjiSection,
} from "../search/WordDetailScreen";
import {MeaningSection} from "../reference/ReferenceSenses";
import {SearchKanjiScreen, SearchRadicalScreen, SearchVocabularyScreen} from "../search/ReferenceScreen";
import {kanjiReferenceLabel, showKanjiStrip, useKanjiReferenceSource} from "../kanjiReference";
import {AnkiCardCustomizer, type AnkiCardSentenceContext} from "../search/AnkiCardCustomizer";
import {useAnkiExport} from "../search/useAnkiExport";
import {distinctIdeographs} from "../components";
import {displayHeadword, type SearchResult} from "../../native/GatenDict";
import * as GatenDict from "../../native/GatenDict";
import * as GatenWaniKani from "../../native/GatenWaniKani";
import * as store from "../search/searchStore";
import * as bridge from "../../native/GatenLookupSheet";
import {NoMatchesArt, NoTextArt} from "./LookupEmptyArtwork";
import {sheetCounting} from "./lookupCounting";

/** A page over the entry, walked down by Back before the lookup itself closes. */
type ReferenceTarget =
  | {kind: "kanji"; character: string}
  | {kind: "radical"; id: number}
  | {kind: "vocabulary"; word: string};

/**
 * The results list's row gap, flattened for the sheet. It is a module-scope component rather than
 * an inline arrow because `ItemSeparatorComponent` compares component types: a new one each render
 * would remount every separator.
 */
const FlatRowSeparator = () => <SearchRowSeparator flat />;

function LookupSheetRoot({sessionId}: {sessionId?: string}) {
  const {colors} = useTheme();
  const insets = useSafeAreaInsets();
  const reducedMotion = useReducedMotion();
  const anki = useAnkiExport();
  // The overlay's own search store: sharing the dictionary, history and UI with Home, but never its
  // searchActive, query or results.
  const lookupSearch = store.useSearchStore();

  const [state, setState] = useState<bridge.LookupSheetState>({
    sessionId: sessionId ?? "",
    mode: "hidden",
    source: "",
    words: [],
    selected: 0,
    touched: -1,
    query: "",
    emptyKind: null,
    cropToSentence: true,
  });
  const [searchOpen, setSearchOpen] = useState(false);
  // Counts the openings of the search layer, which stays mounted while closed.
  const [searchVisit, setSearchVisit] = useState(0);
  const [searchedEntry, setSearchedEntry] = useState<SearchResult | null>(null);
  const [searchedQuery, setSearchedQuery] = useState<string | null>(null);
  // How the searched entry was reached: a search result counts as a lookup, a word reopened from the
  // recently-looked-up list does not.
  const [searchedOrigin, setSearchedOrigin] = useState<"search" | "recent">("search");
  // Counts the reader's own tab picks since native last published; zero means the shown tab is the
  // one native opened on, which is only a lookup when it is the word the finger landed on.
  const [pickSerial, setPickSerial] = useState(0);
  const [references, setReferences] = useState<ReferenceTarget[]>([]);
  const [wanikaniConfigured, setWanikaniConfigured] = useState(false);
  const [customizerOpen, setCustomizerOpen] = useState(false);
  const input = useRef<TextInput>(null);

  // The physical display, read once at mount — not the live window, which the IME can resize in this
  // service window without the phone changing orientation.
  const screen = useRef(Dimensions.get("screen")).current;
  const landscape = screen.width > screen.height;
  const screenHeight = screen.height;
  // The portrait snaps: the landing height and the search height, the landing one shared by the
  // entry and every page opened over it.
  const collapsedHeight = Math.round(screenHeight * 0.7);
  const expandedHeight = Math.round(screenHeight * 0.92);
  // One value drives the whole search transition: the shell height, the landing content's fade and
  // the search content's reveal. Reassigning a timing interrupts the running one, so a rapid
  // open/back reverses from wherever it is.
  const searchProgress = useSharedValue(0);

  // The move itself, and its one authority: the shell animates, the field focuses on open and
  // gives up native text entry on close, and the accessibility tree follows the visible layer.
  useEffect(() => {
    searchProgress.value = withTiming(searchOpen ? 1 : 0, {
      duration: reducedMotion ? 0 : 240,
      easing: Easing.bezier(0.2, 0, 0, 1),
    });
    if (searchOpen) {
      setSearchVisit((visit) => visit + 1);
      input.current?.focus();
    } else {
      input.current?.blur();
      bridge.setTextEntryActive(false);
    }
  }, [searchOpen, reducedMotion, searchProgress]);

  // Landscape fills the shell, so only portrait has a height to animate.
  const shellStyle = useAnimatedStyle(() => {
    if (landscape) return {};
    return {height: collapsedHeight + (expandedHeight - collapsedHeight) * searchProgress.value};
  });
  // The landing content is pushed out of the way and the search content arrives below the field.
  const landingStyle = useAnimatedStyle(() => ({
    opacity: 1 - searchProgress.value,
    transform: [{translateY: -16 * searchProgress.value}],
  }));
  const searchLayerStyle = useAnimatedStyle(() => ({
    opacity: searchProgress.value,
    transform: [{translateY: 20 * (1 - searchProgress.value)}],
  }));

  // One state from native rebuilds the whole sheet. The listener is registered first, then the
  // mount reports itself ready: native holds the latest state until that handshake and flushes it
  // then, so a state built while the surface was still loading is never emitted into a runtime
  // with no listener. States from another lookup session are dropped, so a stale surface can never
  // apply a newer lookup's state.
  useEffect(() => {
    const belongs = (parsed: bridge.LookupSheetState) =>
      sessionId == null || parsed.sessionId === sessionId;
    const subscription = bridge.addLookupSheetStateListener((raw) => {
      const parsed = bridge.parseState(raw);
      if (!belongs(parsed)) return;
      setState(parsed);
      setPickSerial(0);
      setSearchOpen(false);
      setSearchedEntry(null);
      setSearchedQuery(null);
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
      } else if (searchOpen) {
        setSearchOpen(false);
      } else {
        bridge.close();
      }
      return true;
    });
    return () => subscription.remove();
  }, [closeReference, customizerOpen, references.length, searchOpen]);

  const selectedWord = state.words[state.selected] ?? state.words[0] ?? null;
  const displayedEntry = useMemo<SearchResult | null>(() => {
    if (searchedEntry != null) return searchedEntry;
    return selectedWord?.entries[0] ?? null;
  }, [searchedEntry, selectedWord]);

  const sentenceContext = useMemo<AnkiCardSentenceContext | undefined>(() => {
    if (displayedEntry == null) return undefined;
    if (searchedEntry == null && selectedWord != null) {
      return {
        sentence: selectedWord.context,
        surface: selectedWord.surface,
        start: selectedWord.start,
        end: selectedWord.end,
        sentenceBoxes: selectedWord.sentenceBoxes,
        cropToSentence: state.cropToSentence,
        inOverlay: true,
      };
    }
    return {
      sentence: "",
      surface: displayHeadword(displayedEntry),
      cropToSentence: state.cropToSentence,
      inOverlay: true,
    };
  }, [displayedEntry, searchedEntry, selectedWord, state.cropToSentence]);

  useEffect(() => {
    if (displayedEntry == null) return;
    setCustomizerOpen(false);
    void GatenWaniKani.isConfigured().then(setWanikaniConfigured);
    void anki.prepareExport(
      displayedEntry,
      searchedEntry == null && selectedWord != null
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
  }, [displayedEntry, searchedEntry, selectedWord, state.cropToSentence]);

  // The words this sheet already put in the recent list and the tally. A word counts once per
  // lookup however often the reader flips back to its tab, and a republished state (the sheet
  // exiting on Select again) never counts the first tab again.
  const rememberedIds = useRef(new Set<number>());
  const countedIds = useRef(new Set<number>());
  // How often the shown word was looked up in 30 days, read after this showing is counted.
  const [lookupCount, setLookupCount] = useState<{entryId: number; count: number} | null>(null);
  useEffect(() => {
    if (displayedEntry == null) return;
    let cancelled = false;
    const entry = displayedEntry;
    // Only the word the reader opened counts: the one the finger landed on, a tab they picked, a
    // search result they picked. The other words in the tapped line are only shown as tabs.
    const counting =
      state.mode === "hidden"
        ? {tally: null, remember: false}
        : sheetCounting({
            searchedOrigin: searchedEntry == null ? null : searchedOrigin,
            picked: pickSerial > 0,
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
  }, [displayedEntry, pickSerial, state.mode]);

  const searchState = useSyncExternalStore(lookupSearch.subscribe, lookupSearch.getState);
  const searchRowsData = useMemo(
    () => searchRows(searchState),
    [searchState.hits, searchState.hitsQuery, searchState.query],
  );

  useEffect(() => {
    if (searchOpen) {
      lookupSearch.loadRecentSearches();
    }
  }, [searchOpen, lookupSearch]);

  const searchNotice =
    searchState.status === "unsupported" ? (
      <SearchNotice
        icon="translate"
        title="Search by word or meaning"
        body="Type kanji, kana, romaji, or an English word."
      />
    ) : searchState.status === "failed" ? (
      <SearchNotice
        icon="error"
        title="The dictionary could not be read"
        body={searchState.error ?? "The dictionary could not be opened."}
        action={{label: "Try again", onPress: lookupSearch.retrySearch}}
      />
    ) : searchState.status === "searching" ? (
      <SearchNotice spin title={SEARCHING_NOTICE_TITLE} />
    ) : searchState.status === "results" ? (
      <SearchNotice
        icon="search"
        title={`No matches for ${searchState.query}`}
        body="Check the spelling, or try a shorter word. A dictionary form matches best — 食べる rather than 食べた."
      />
    ) : null;

  const pickSearched = useCallback(
    (entryId: number) => {
      const hit = lookupSearch.hitFor(entryId);
      if (hit != null) {
        const committedQuery = lookupSearch.getState().hitsQuery;
        lookupSearch.rememberSearchedQuery(committedQuery);
        setSearchedEntry(hit);
        setSearchedQuery(committedQuery);
        setSearchedOrigin("search");
      }
      input.current?.blur();
      setSearchOpen(false);
    },
    [lookupSearch],
  );

  /**
   * A word from the recently-looked-up list: shown in the sheet the way a search result is — the
   * sheet has no Word details page of its own — but reopened rather than looked up, so not counted.
   */
  const pickRecent = useCallback((entry: SearchResult) => {
    setSearchedEntry(entry);
    setSearchedQuery(null);
    setSearchedOrigin("recent");
    input.current?.blur();
    setSearchOpen(false);
  }, []);

  // A WaniKani page opened over the entry is a nested layer of the same shell: the shell's height
  // and the landing content's own scroll state are untouched, and the page crossfades in.
  const reference = references[references.length - 1];
  const referenceKey =
    reference == null
      ? "entry"
      : reference.kind === "kanji"
        ? `kanji:${reference.character}`
        : reference.kind === "vocabulary"
          ? `vocabulary:${reference.word}`
          : `radical:${reference.id}`;

  // The panel's laid-out rect, in the backdrop's own coordinates — the Pressable fills the backdrop,
  // so a press's locationX/locationY are read in the same space. Null until the first layout.
  const panelFrame = useRef<LayoutRectangle | null>(null);

  // The dimmed area around the panel is the way out: a press outside the panel dismisses — or closes
  // an open search first — while a press on the panel's own blank space never does.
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
      if (searchOpen) setSearchOpen(false);
      else if (customizerOpen) setCustomizerOpen(false);
      else bridge.close();
    },
    [customizerOpen, searchOpen],
  );

  // A hidden mode is the surface waiting for its first result, or the panel's own exit: rendering
  // nothing here lets Reanimated play the exit instead of the surface blinking out.
  if (state.mode === "hidden") return null;

  return (
    <View style={styles.backdrop} pointerEvents="box-none">
      <Pressable
        style={StyleSheet.absoluteFill}
        accessible={false}
        importantForAccessibility="no"
        onPress={onBackdropPress}
      />
      <Animated.View
        entering={reducedMotion ? undefined : SlideInDown}
        exiting={reducedMotion ? undefined : SlideOutDown}
        onLayout={(event) => {
          panelFrame.current = event.nativeEvent.layout;
        }}
        style={[
          styles.panel,
          {backgroundColor: colors.surface},
          // Landscape fills the shell, clearing the status bar the frozen frame still shows.
          landscape && {flex: 1, marginTop: insets.top},
          shellStyle,
        ]}
      >
        <Animated.View
          style={[styles.layer, landingStyle]}
          pointerEvents={searchOpen || customizerOpen ? "none" : "auto"}
          accessibilityElementsHidden={searchOpen || customizerOpen}
          importantForAccessibility={searchOpen || customizerOpen ? "no-hide-descendants" : "auto"}
        >
          {reference != null ? (
            <Animated.View
              key={referenceKey}
              entering={reducedMotion ? undefined : FadeIn.duration(170)}
              exiting={reducedMotion ? undefined : FadeOut.duration(120)}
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
            <EmptyState
              kind={state.emptyKind}
              source={state.source}
              onSearch={() => setSearchOpen(true)}
            />
          ) : (
            <EntryDetail
              entry={displayedEntry}
              lookupCount={lookupCount?.entryId === displayedEntry.id ? lookupCount.count : null}
              words={state.words}
              selected={state.selected}
              searched={searchedEntry != null}
              searchedQuery={searchedQuery}
              source={state.source}
              anki={anki}
              sentenceContext={sentenceContext}
              wanikaniConfigured={wanikaniConfigured}
              onSelectWord={(index) => {
                setSearchedEntry(null);
                setState((s) => ({...s, selected: index}));
                setPickSerial((serial) => serial + 1);
              }}
              onOpenKanji={(character) => setReferences((s) => [...s, {kind: "kanji", character}])}
              onOpenVocabulary={(word) => setReferences((s) => [...s, {kind: "vocabulary", word}])}
              onOpenCustomizer={() => setCustomizerOpen(true)}
              onSearch={() => setSearchOpen(true)}
              onSelectAgain={() => bridge.selectAgain()}
              onClose={() => bridge.close()}
            />
          )}
        </Animated.View>

        {customizerOpen && displayedEntry != null && !searchOpen && references.length === 0 && (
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

        <Animated.View
          style={[StyleSheet.absoluteFill, searchLayerStyle]}
          pointerEvents={searchOpen ? "auto" : "none"}
          accessibilityElementsHidden={!searchOpen}
          importantForAccessibility={searchOpen ? "auto" : "no-hide-descendants"}
        >
          <KeyboardAvoidingView behavior="padding" style={styles.flex}>
            <View style={[styles.toolbar, {borderBottomColor: colors.outlineVariant}]}>
              <IconButton
                name="arrow_back"
                accessibilityLabel="Back to lookup"
                onPress={() => setSearchOpen(false)}
              />
              <Text style={[typeScale.titleLarge, styles.toolbarTitle, {color: colors.onSurface}]}>
                Search dictionary
              </Text>
              <IconButton
                name="close"
                accessibilityLabel="Close lookup"
                onPress={() => bridge.close()}
              />
            </View>
            <View style={styles.fieldWrap}>
              <SearchField
                flat
                inputRef={input}
                query={searchState.query}
                queryLimited={searchState.queryLimited}
                onChangeQuery={lookupSearch.onQueryChange}
                onFocus={() => bridge.setTextEntryActive(true)}
                onBlur={() => bridge.setTextEntryActive(false)}
                onSearch={() => {
                  input.current?.blur();
                  lookupSearch.searchNow();
                }}
              />
            </View>
            <FlatList<SearchRow>
              data={searchRowsData}
              keyExtractor={searchRowKey}
          initialNumToRender={8}
          windowSize={7}
          removeClippedSubviews
              renderItem={({item}) => <SearchRowItem flat row={item} onOpen={pickSearched} />}
              ItemSeparatorComponent={FlatRowSeparator}
              contentContainerStyle={[
                SEARCH_LIST_CONTENT,
                {paddingBottom: spacing.xxl + insets.bottom},
              ]}
              ListHeaderComponent={
                searchState.query.length === 0 ? (
                  <SearchIdlePrompt onOpenLookup={pickRecent} visit={searchVisit} />
                ) : null
              }
              ListEmptyComponent={
                searchState.query.length > 0 && searchNotice != null ? searchNotice : null
              }
              keyboardShouldPersistTaps="handled"
              keyboardDismissMode="on-drag"
              showsVerticalScrollIndicator={false}
            />
          </KeyboardAvoidingView>
        </Animated.View>
      </Animated.View>
    </View>
  );
}

/** The empty sheet: the mark for the fact, its caption, and nothing else — the toolbar keeps the
 * search and reselect actions, so no standalone button competes with the illustration. */
function EmptyState({
  kind,
  source,
  onSearch,
}: {
  kind: "noText" | "noMatches" | null;
  source: string;
  onSearch: () => void;
}) {
  const {colors} = useTheme();
  const noText = kind !== "noMatches";
  return (
    <View style={styles.emptyBody}>
      <View style={styles.toolbarInner}>
        <IconButton name="search" accessibilityLabel="Search dictionary" onPress={onSearch} />
        <View style={styles.spacer} />
        <IconButton name="close" accessibilityLabel="Close lookup" onPress={() => bridge.close()} />
      </View>
      <View style={styles.emptyGroup}>
        {noText ? <NoTextArt size={140} /> : <NoMatchesArt size={140} />}
        <Text style={[typeScale.bodyMedium, styles.emptyMessage, {color: colors.onSurfaceVariant}]}>
          {noText ? "No text found" : "No dictionary matches"}
        </Text>
        {/* Nothing was read: the tap or the circle landed on no readable text, so the caption says
            what happened and the line under it says what to do instead — the lasso reads a crop
            the tap cannot, and the reader has no other way to learn that from this sheet. */}
        {noText && (
          <Text style={[typeScale.bodySmall, styles.emptySource, {color: colors.onSurfaceVariant}]}>
            Circle the text on screen to look it up.
          </Text>
        )}
        {!noText && source.length > 0 && (
          <Text style={[typeScale.bodySmall, styles.emptySource, {color: colors.onSurfaceVariant}]}>
            {source}
          </Text>
        )}
        {/* The same reselect the toolbar used to carry, as accent text under the caption: the
            circular arrow leaves the toolbar, and the action it stood for stays reachable. */}
        <PressableScale
          accessibilityRole="button"
          accessibilityLabel="Search again"
          onPress={() => bridge.selectAgain()}
          style={styles.emptyAction}
        >
          <Text style={[typeScale.labelLarge, {color: colors.accent}]}>Search again</Text>
        </PressableScale>
      </View>
    </View>
  );
}

/** The entry sheet: word tabs (when the selection resolved several), the shared entry sections, and
 * the Anki footer — the same components the Home word detail renders. The Anki action is the
 * content's own last item in both orientations, never a bar pinned to the panel's bottom. */
function EntryDetail({
  entry,
  lookupCount,
  words,
  selected,
  searched,
  searchedQuery,
  source,
  anki,
  sentenceContext,
  wanikaniConfigured,
  onSelectWord,
  onOpenKanji,
  onOpenVocabulary,
  onOpenCustomizer,
  onSearch,
  onSelectAgain,
  onClose,
}: {
  entry: SearchResult;
  lookupCount: number | null;
  words: bridge.LookupSheetWord[];
  selected: number;
  searched: boolean;
  searchedQuery: string | null;
  source: string;
  anki: ReturnType<typeof useAnkiExport>;
  sentenceContext?: AnkiCardSentenceContext;
  wanikaniConfigured: boolean;
  onSelectWord: (index: number) => void;
  onOpenKanji: (character: string) => void;
  onOpenVocabulary: (word: string) => void;
  onOpenCustomizer: () => void;
  onSearch: () => void;
  onSelectAgain: () => void;
  onClose: () => void;
}) {
  const {colors} = useTheme();
  const insets = useSafeAreaInsets();
  // The chosen reference decides whether the kanji tiles have anywhere to go and what they say.
  const kanjiReference = useKanjiReferenceSource();
  const exportState = anki.exportFor(entry.id);
  const entryScroll = useRef<ScrollView>(null);
  // AddToAnkiBar draws nothing unless AnkiDroid is ready, and the in-flow case must not double its gap.
  const ankiBarPresent = anki.ankiStatus === "ready";
  return (
    <View style={styles.entryRoot}>
      <View style={[styles.toolbarInner, {borderBottomColor: colors.outlineVariant}]}>
        <IconButton name="search" accessibilityLabel="Search dictionary" onPress={onSearch} />
        <View style={styles.spacer} />
        <IconButton name="refresh" accessibilityLabel="Select again" onPress={onSelectAgain} />
        <IconButton name="close" accessibilityLabel="Close lookup" onPress={onClose} />
      </View>
      {!searched && words.length > 1 && (
        <ScrollView
          horizontal
          showsHorizontalScrollIndicator={false}
          style={styles.tabsScroll}
          contentContainerStyle={styles.tabs}
        >
          {words.map((word, index) => (
            <PressableScale
              key={`${word.surface}-${index}`}
              accessibilityRole="button"
              accessibilityState={{selected: index === selected}}
              onPress={() => onSelectWord(index)}
              style={[styles.tab, index === selected && {borderBottomColor: colors.primary}]}
            >
              <Text
                style={[
                  typeScale.titleMedium,
                  {color: index === selected ? colors.primary : colors.onSurfaceVariant},
                ]}
              >
                {word.entries[0] ? displayHeadword(word.entries[0]) : word.surface}
              </Text>
            </PressableScale>
          ))}
        </ScrollView>
      )}
      {searched && searchedQuery != null && searchedQuery.length > 0 && (
        <Text style={[typeScale.bodySmall, styles.searchedFrom, {color: colors.onSurfaceVariant}]}>
          Searched: {searchedQuery}
        </Text>
      )}
      <ScrollView
        ref={entryScroll}
        style={styles.entryScroll}
        contentContainerStyle={[
          styles.entryContent,
          // The in-flow bar supplies the last gap when it draws; when Anki is unavailable the
          // scroller pads for the screen edge itself.
          {paddingBottom: ankiBarPresent ? 0 : insets.bottom + spacing.xl},
        ]}
        showsVerticalScrollIndicator={false}
      >
        <HeadwordSection hit={entry} lookupCount={lookupCount} />
        {/* Keyed by entry so another word starts with its lists collapsed. */}
        <MeaningSection key={`meanings-${entry.id}`} glosses={entry.glosses} partsOfSpeech={entry.pos} />
        <OtherSpellingsRow
          key={`spellings-${entry.id}`}
          primary={displayHeadword(entry)}
          spellings={entry.kanji}
        />
        {showKanjiStrip(kanjiReference, wanikaniConfigured) && (
          <WordKanjiSection
            flat
            label={kanjiReferenceLabel(kanjiReference)}
            characters={distinctIdeographs(displayHeadword(entry))}
            vocabularyWord={displayHeadword(entry)}
            vocabularyReloadKey={wanikaniConfigured ? 1 : 0}
            onOpenKanji={onOpenKanji}
            onOpenVocabulary={onOpenVocabulary}
          />
        )}
        {/* The same corpus section the word detail page carries, so the overlay's entry is exactly
            as complete as the full page it mirrors. */}
        <ExampleSentencesSection key={entry.id} term={displayHeadword(entry)} />
        {/* The Anki action ends the entry's content in both orientations, so the reader scrolls to
            it with the entry it belongs to, drawn as the entry's own last section. */}
        <AddToAnkiBar
          entry={entry}
          anki={anki}
          exportState={exportState}
          sentenceContext={sentenceContext}
          onOpenCustomizer={onOpenCustomizer}
          onInlineConfirmLayout={() => entryScroll.current?.scrollToEnd()}
        />
      </ScrollView>
    </View>
  );
}

/** Wraps the root in the providers the Home tab already assumes. */
export function LookupSheetApp({sessionId}: {sessionId?: string} = {}) {
  // One scoped store per mounted surface (the surface remounts per lookup session), so the
  // overlay's search is as ephemeral as the sheet itself and never Home's state.
  const [searchStore] = useState(() => store.createSearchStore());
  return (
    <GestureHandlerRootView style={styles.flex}>
      <SafeAreaProvider>
        <ThemeProvider>
          <store.SearchStoreContext.Provider value={searchStore}>
            <LookupSheetRoot sessionId={sessionId} />
          </store.SearchStoreContext.Provider>
        </ThemeProvider>
      </SafeAreaProvider>
    </GestureHandlerRootView>
  );
}

const styles = StyleSheet.create({
  flex: {flex: 1},
  backdrop: {flex: 1, justifyContent: "flex-end"},
  panel: {
    width: "100%",
    maxWidth: MAX_CONTENT_WIDTH,
    alignSelf: "center",
    borderTopLeftRadius: shape.medium,
    borderTopRightRadius: shape.medium,
    overflow: "hidden",
  },
  // The shell now has a definite animated height, so its layers can fill it: the landing layer is
  // the entry and the WaniKani page opened over it, and the body scrolls inside.
  layer: {flex: 1},
  entryRoot: {flex: 1},
  entryScroll: {flex: 1},

  toolbar: {
    flexDirection: "row",
    alignItems: "center",
    paddingHorizontal: spacing.s,
    minHeight: 52,
  },
  toolbarInner: {
    flexDirection: "row",
    alignItems: "center",
    paddingHorizontal: spacing.s,
    minHeight: 52,
    borderBottomWidth: 1,
  },
  toolbarTitle: {flex: 1, marginHorizontal: spacing.s},
  spacer: {flex: 1},
  fieldWrap: {paddingTop: spacing.s},
  // The tab rail holds its content's own height: without this it is the one flexible row in the
  // capped, content-sized panel, so the body's shrink pulled it down to its padding and the labels
  // collapsed with it.
  tabsScroll: {flexGrow: 0, flexShrink: 0},
  tabs: {paddingHorizontal: spacing.l, paddingVertical: spacing.m, gap: spacing.s},
  // A bare label, not a pill: the panel already paints the surface, so the selection is the design
  // language's word tab — `primary` ink over a 2 dp `primary` bottom rule. The rule is drawn on
  // every tab, transparent when unselected, so the rail keeps one height; the 48 dp floor keeps the
  // target whole without a box around it.
  tab: {
    minHeight: 48,
    justifyContent: "center",
    paddingHorizontal: spacing.l,
    paddingVertical: spacing.s,
    borderBottomWidth: 2,
    borderBottomColor: "transparent",
  },
  entryContent: {paddingHorizontal: spacing.contentInset, paddingTop: spacing.xl, paddingBottom: spacing.xxl},
  searchedFrom: {paddingHorizontal: spacing.contentInset, paddingTop: spacing.m},
  emptyBody: {flex: 1, paddingBottom: spacing.xxl},
  emptyGroup: {
    flex: 1,
    alignItems: "center",
    justifyContent: "center",
    paddingHorizontal: spacing.l,
  },
  emptyMessage: {marginTop: spacing.l, textAlign: "center"},
  emptySource: {marginTop: spacing.xs, textAlign: "center"},
  // Accent text, not a button: a comfortable hit area without a filled or outlined shape.
  emptyAction: {marginTop: spacing.m, paddingVertical: spacing.s, paddingHorizontal: spacing.m},
});
