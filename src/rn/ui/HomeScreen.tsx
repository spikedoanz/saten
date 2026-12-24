/**
 * Gaten
 * Copyright (C) 2026 Anurag Raut
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

import React, {useCallback, useEffect, useMemo, useRef} from "react";
import {
  BackHandler,
  FlatList,
  KeyboardAvoidingView,
  StyleSheet,
  TextInput,
  View,
  useWindowDimensions,
} from "react-native";
import {useSafeAreaInsets} from "react-native-safe-area-context";
import {useIsFocused} from "@react-navigation/native";
import type {CompositeScreenProps} from "@react-navigation/native";
import type {MaterialTopTabScreenProps} from "@react-navigation/material-top-tabs";
import type {NativeStackScreenProps} from "@react-navigation/native-stack";
import Animated, {
  FadeInDown,
  FadeInRight,
  FadeInUp,
  FadeOutRight,
  FadeOutUp,
  LinearTransition,
  useReducedMotion,
} from "react-native-reanimated";
import {Icon} from "./components";
import {SupportPrompt} from "./support/SupportPrompt";
import {useTheme} from "./theme";
import {BOTTOM_BAR_HEIGHT, CONTENT_COLUMN, contentInsetFor, MAX_CONTENT_WIDTH, PAGE_EASING_REANIMATED, spacing} from "./tokens";
import {HomeDashboard} from "./home/HomeDashboard";
import {GatenWordmark, wordmarkLineHeight} from "./home/GatenWordmark";
import {CaptionStatusButton, useCaptionStatus} from "./home/CaptionStatus";
import {LookupStatusButton, useLookupStatus} from "./home/LookupStatus";
import {
  SEARCH_LIST_CONTENT,
  SearchIdlePrompt,
  SearchField,
  SearchRowItem,
  searchRowKey,
  SearchRowSeparator,
  searchRows,
  type SearchRow,
} from "./search/searchParts";
import {PressableScale} from "./PressableScale";
import * as store from "./search/searchStore";
import {displayHeadword, type SearchResult} from "../native/GatenDict";
import {
  addedFrequentMessage,
  hiddenFrequentMessage,
  undoAddFailedMessage,
} from "./search/frequentLookups";
import {Snackbar} from "./Snackbar";
import {SEARCHING_NOTICE_TITLE, SearchNotice} from "./search/SearchScreen";
import {
  openSettingsPage,
  type HomeStackParamList,
  type RootTabParamList,
  type WordOrigin,
} from "./navigation";
import {useHomeDashboard, type FrequentNotice} from "./home/useHomeDashboard";
import {reviewStore} from "./review/review-store";

type HomeScreenProps = Partial<
  CompositeScreenProps<
    NativeStackScreenProps<HomeStackParamList, "HomeTab">,
    MaterialTopTabScreenProps<RootTabParamList>
  >
> & {
  onOpenWord?: (entryId: number, origin: WordOrigin) => void;
  /** Opens the review flow on AnkiDroid — its deck list, or the state that stops it. */
  onOpenAnki?: () => void;
  /** Opens the review flow on WaniKani — its connection state, or its queue. */
  onOpenWaniKani?: () => void;
  /** Reports the root's first real layout, for the completed setup's handoff. */
  onReady?: () => void;
};

export function HomeScreen({
  navigation,
  onOpenWord,
  onOpenAnki,
  onOpenWaniKani,
  onReady,
}: HomeScreenProps) {
  const {colors} = useTheme();
  const {width, fontScale} = useWindowDimensions();
  const insets = useSafeAreaInsets();
  const contentInset = contentInsetFor(width);
  const reducedMotion = useReducedMotion();
  const focused = useIsFocused();
  const home = useHomeDashboard(focused);
  const lookup = useLookupStatus(focused);
  const captionState = useCaptionStatus(focused);

  const searchState = store.useSearchState();
  const rows = useMemo(
    () => searchRows(searchState),
    [searchState.hits, searchState.hitsQuery, searchState.query],
  );
  const searching = store.normalizeQuery(searchState.query).length > 0;
  const searchMode = searchState.searchActive || searching;

  /** The Screen lookup page, on Home's own stack, the way a card or a reference chip opens one. */
  const openLookupSettings = useCallback(() => {
    if (navigation == null) {
      return;
    }
    openSettingsPage(navigation, "lookup");
  }, [navigation]);

  const openCaptionSettings = useCallback(() => {
    if (navigation == null) {
      return;
    }
    openSettingsPage(navigation, "captions");
  }, [navigation]);

  const searchInput = useRef<TextInput>(null);
  const list = useRef<FlatList<SearchRow>>(null);
  const restored = useRef(false);
  const searchTransitioned = useRef(false);
  const motionDuration = reducedMotion ? 0 : SEARCH_TRANSITION_MS;
  // Keep startup layout adjustments instant; animate only after search is activated.
  const layoutTransition = searchMode || searchTransitioned.current
    ? LinearTransition.duration(motionDuration).easing(PAGE_EASING_REANIMATED)
    : undefined;

  /** Restores the shared search list's last position after a Home tab remount. */
  const restoreScroll = () => {
    if (!searching || restored.current) {
      return;
    }
    restored.current = true;
    if (store.searchScroll.offset > 0) {
      list.current?.scrollToOffset({offset: store.searchScroll.offset, animated: false});
    }
  };

  const enterSearch = useCallback(() => {
    // A lookup overlay can add a recent search while Home stays mounted underneath it.
    store.loadRecentSearches();
    if (!searchMode) {
      store.searchScroll.offset = 0;
      list.current?.scrollToOffset({offset: 0, animated: false});
    }
    searchTransitioned.current = true;
    store.setSearchActive(true);
  }, [searchMode]);

  const exitSearch = useCallback(() => {
    searchInput.current?.blur();
    store.onQueryChange("");
    store.searchScroll.offset = 0;
    restored.current = true;
    store.setSearchActive(false);
    list.current?.scrollToOffset({offset: 0, animated: false});
  }, []);

  useEffect(() => {
    if (searchMode) {
      searchTransitioned.current = true;
    }
  }, [searchMode]);

  // The words the empty prompt offers are the ones kept on this device; read once, on the screen
  // that shows them.
  useEffect(() => {
    store.loadRecentSearches();
  }, []);

  useEffect(() => {
    if (!focused || !searchMode) {
      return;
    }
    const subscription = BackHandler.addEventListener("hardwareBackPress", () => {
      exitSearch();
      return true;
    });
    return () => subscription.remove();
  }, [exitSearch, focused, searchMode]);

  const openRow = useCallback(
    (entryId: number, origin: WordOrigin) => {
      searchInput.current?.blur();
      if (onOpenWord != null) {
        onOpenWord(entryId, origin);
        return;
      }
      navigation?.navigate("Word", {entryId, origin});
    },
    [navigation, onOpenWord],
  );

  /**
   * Opening a result also remembers the query that found it: a word the reader searched with, even
   * if the search was only the debounce's and never went through the keyboard's search action.
   */
  const openSearchRow = useCallback(
    (entryId: number) => {
      store.rememberSearchedQuery(store.getSearchState().hitsQuery);
      openRow(entryId, "search");
    },
    [openRow],
  );

  /** A word from the search screen's recently-looked-up list: reopened, not counted as a lookup. */
  const openRecentLookup = useCallback(
    (entry: SearchResult) => {
      store.primeRecentLookupHits([entry]);
      openRow(entry.id, "recent");
    },
    [openRow],
  );

  /**
   * The review flow's two service screens. Opening one means asking the review store for that
   * service's step *and* pushing the page, so a tap on Home's Anki or WaniKani card lands on that
   * service rather than on a page that has to be tapped again. The shell owns both when it passes the
   * callback; without one — a mount that has no tab above it — this screen does the same two things
   * itself, exactly as it does for a word or a settings page.
   */
  const openAnki = useCallback(() => {
    if (onOpenAnki != null) {
      onOpenAnki();
      return;
    }
    reviewStore.openAnki();
    navigation?.push("Review");
  }, [navigation, onOpenAnki]);

  const openWaniKani = useCallback(() => {
    if (onOpenWaniKani != null) {
      onOpenWaniKani();
      return;
    }
    reviewStore.openWaniKani();
    navigation?.push("Review");
  }, [navigation, onOpenWaniKani]);

  const searchStateNotice =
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
        action={{label: "Try again", onPress: store.retrySearch}}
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

  const listHeader = searchMode
    ? searching
      ? null
      : (
          <Animated.View
            key="search-prompt"
            entering={FadeInDown.duration(motionDuration).easing(PAGE_EASING_REANIMATED)}
            exiting={FadeOutUp.duration(motionDuration).easing(PAGE_EASING_REANIMATED)}
          >
            <SearchIdlePrompt onOpenLookup={openRecentLookup} />
          </Animated.View>
        )
    : (
        <Animated.View
          key="home-dashboard"
          entering={searchTransitioned.current
            ? FadeInDown.duration(motionDuration).easing(PAGE_EASING_REANIMATED)
            : undefined}
          exiting={FadeOutUp.duration(motionDuration).easing(PAGE_EASING_REANIMATED)}
        >
          <HomeDashboard
            home={home}
            onOpenAnki={openAnki}
            onOpenWaniKani={openWaniKani}
            onOpenWord={openRow}
          />
        </Animated.View>
      );

  return (
    <View
      onLayout={onReady}
      style={[
        styles.root,
        {
          backgroundColor: colors.background,
          // The context insets are already resolved when this screen mounts, so the first frame is
          // laid out with them. The native SafeAreaView applied its padding through a state update
          // after attach, which let the first frame draw with the wordmark under the status bar.
          paddingTop: insets.top,
          paddingLeft: insets.left,
          paddingRight: insets.right,
        },
      ]}
    >
      <KeyboardAvoidingView behavior="padding" style={styles.root}>
        <View style={styles.topHeader}>
          <Animated.View style={[styles.headerColumn, {paddingHorizontal: contentInset}]} layout={layoutTransition}>
            {!searchMode && (
              // The mark keeps its own line box, margins and scale: the row is sized by that box,
              // so the status button's 48 dp target is centred on the mark's row and overhangs it
              // rather than growing the header or moving the search field below.
              <Animated.View
                style={[styles.brandRow, {height: wordmarkLineHeight(fontScale)}]}
                entering={searchTransitioned.current
                  ? FadeInUp.duration(motionDuration).easing(PAGE_EASING_REANIMATED)
                  : undefined}
                exiting={FadeOutUp.duration(motionDuration).easing(PAGE_EASING_REANIMATED)}
              >
                <View accessible accessibilityRole="header" accessibilityLabel="Gaten">
                  <GatenWordmark />
                </View>
                <View style={styles.brandSpacer} />
                <CaptionStatusButton
                  sessionState={captionState}
                  onOpenSettings={openCaptionSettings}
                />
                <LookupStatusButton
                  state={lookup.state}
                  onOpenSettings={openLookupSettings}
                />
              </Animated.View>
            )}
            <Animated.View style={styles.searchRow} layout={layoutTransition}>
              <Animated.View style={styles.searchField} layout={layoutTransition}>
                <SearchField
                  compact
                  inputRef={searchInput}
                  query={searchState.query}
                  queryLimited={searchState.queryLimited}
                  onChangeQuery={store.onQueryChange}
                  onFocus={enterSearch}
                  onSearch={() => {
                    searchInput.current?.blur();
                    store.searchNow();
                  }}
                />
              </Animated.View>
              {searchMode && (
                <Animated.View
                  entering={FadeInRight.duration(motionDuration).easing(PAGE_EASING_REANIMATED)}
                  exiting={FadeOutRight.duration(motionDuration).easing(PAGE_EASING_REANIMATED)}
                >
                  <PressableScale
                    accessibilityRole="button"
                    accessibilityLabel={searchState.query.length > 0 ? "Clear search" : "Cancel search"}
                    onPress={() => {
                      if (store.getSearchState().query.length > 0) {
                        store.onQueryChange("");
                      } else {
                        exitSearch();
                      }
                    }}
                    style={[styles.cancelSearch, {borderColor: colors.outlineVariant}]}
                  >
                    <Icon name="close" size={20} color={colors.accent} />
                  </PressableScale>
                </Animated.View>
              )}
            </Animated.View>
          </Animated.View>
        </View>
        <FlatList<SearchRow>
          ref={list}
          showsVerticalScrollIndicator={false}
          showsHorizontalScrollIndicator={false}
          data={rows}
          keyExtractor={searchRowKey}
          initialNumToRender={8}
          windowSize={7}
          removeClippedSubviews
          renderItem={({item}) => (
            <Animated.View
              entering={FadeInDown.duration(motionDuration).easing(PAGE_EASING_REANIMATED)}
              exiting={FadeOutUp.duration(motionDuration).easing(PAGE_EASING_REANIMATED)}
            >
              <SearchRowItem row={item} onOpen={openSearchRow} />
            </Animated.View>
          )}
          ItemSeparatorComponent={SearchRowSeparator}
          contentContainerStyle={[
            SEARCH_LIST_CONTENT,
            styles.listContent,
            {
              paddingHorizontal: contentInset,
              // Keep content visible beside the floating bar, with room to scroll the last row above it.
              paddingBottom: searchMode
                ? SEARCH_LIST_CONTENT.paddingBottom
                : BOTTOM_BAR_HEIGHT + insets.bottom + spacing.l,
            },
          ]}
          ListHeaderComponent={listHeader}
          ListEmptyComponent={
            searchMode && searching && searchStateNotice != null ? (
              <Animated.View
                entering={FadeInDown.duration(motionDuration).easing(PAGE_EASING_REANIMATED)}
                exiting={FadeOutUp.duration(motionDuration).easing(PAGE_EASING_REANIMATED)}
              >
                {searchStateNotice}
              </Animated.View>
            ) : null
          }
          keyboardShouldPersistTaps="handled"
          keyboardDismissMode="on-drag"
          onContentSizeChange={restoreScroll}
          onScroll={(event) => {
            if (searchMode) {
              store.searchScroll.offset = event.nativeEvent.contentOffset.y;
            }
          }}
          scrollEventThrottle={16}
        />
      </KeyboardAvoidingView>
      {/* Only while Home is the screen on show: the same gate that keeps it off a pushed page's
          dialogs keeps it off another tab, so it can never stack on a dialog the reader raised. */}
      {focused && <SupportPrompt />}
      {focused && !searchMode && home.frequentNotice != null ? (
        <FrequentSnackbar
          notice={home.frequentNotice}
          onUndo={home.undoFrequentNotice}
          onDismiss={home.dismissFrequentNotice}
        />
      ) : null}
    </View>
  );
}

const styles = StyleSheet.create({
  root: {flex: 1},
  topHeader: {width: "100%"},
  headerColumn: {...CONTENT_COLUMN, paddingTop: spacing.m, paddingBottom: spacing.m},
  searchRow: {
    width: "100%",
    flexDirection: "row",
    alignItems: "center",
    gap: spacing.s,
  },
  searchField: {flex: 1},
  cancelSearch: {
    width: 48,
    height: 48,
    borderRadius: 24,
    borderWidth: 2,
    alignItems: "center",
    justifyContent: "center",
  },
  /**
   * The mark's own row: the wordmark, a flexible spacer, and the lookup-mode status button. The
   * margins are the ones the mark carried on its own before it had a row, and the row's height is
   * set from the mark's line box (see `wordmarkLineHeight`), so the mark renders exactly where and
   * at what size it did — the 48 dp button is centred on that box and overhangs it.
   */
  brandRow: {
    flexDirection: "row",
    alignItems: "center",
    marginTop: 11,
    marginBottom: 20,
  },
  brandSpacer: {flex: 1},
  listContent: {
    paddingHorizontal: spacing.l,
    paddingTop: 0,
    maxWidth: MAX_CONTENT_WIDTH,
  },
});

/** Search mode uses the same short, emphasized transition in both directions. */
const SEARCH_TRANSITION_MS = 220;

/**
 * The snackbar over "Looked up often": what a row's swipe just did, with Undo, or why an Undo
 * could not take the note back out of Anki. A new notice replays the entrance.
 */
function FrequentSnackbar({
  notice,
  onUndo,
  onDismiss,
}: {
  notice: FrequentNotice;
  onUndo: () => void;
  onDismiss: () => void;
}) {
  const headword = displayHeadword(notice.row.entry);
  const message =
    notice.kind === "removed"
      ? hiddenFrequentMessage(headword)
      : notice.kind === "added"
        ? addedFrequentMessage(headword)
        : undoAddFailedMessage(headword, notice.message);
  return (
    <Snackbar
      animationKey={`${notice.kind}-${notice.row.entry.id}`}
      message={message}
      action={notice.kind === "undoFailed" ? undefined : "Undo"}
      onAction={onUndo}
      onDismiss={onDismiss}
    />
  );
}
