/**
 * Gaten
 * Copyright (C) 2026 Anurag Raut
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

/**
 * Example sentences, the same on every surface: one row shape for a sentence and its English, one
 * read of the bundled Tanaka Corpus, and one way of saying that it is loading, empty or failed.
 * Each caller keeps its own heading or disclosure around these.
 */
import React, { useEffect, useState } from "react";
import { StyleSheet, Text, View } from "react-native";
import * as GatenDict from "../../native/GatenDict";
import { LoadingLine } from "../review/review-ui";
import { useTheme } from "../theme";
import { spacing, typeScale } from "../tokens";

export interface ExampleLine {
  japanese: string;
  /** Absent for a note's own sentence, which carries no translation of its own. */
  english?: string | null;
}

/** One row per sentence — the Japanese, then its English under it — split by 1 dp rules. */
export function ReferenceExampleList({ examples }: { examples: readonly ExampleLine[] }) {
  const { colors } = useTheme();
  return (
    <View>
      {examples.map((example, index) => (
        <View
          key={`${index}-${example.japanese}`}
          style={[styles.row, index > 0 && { borderTopWidth: 1, borderTopColor: colors.outlineVariant }]}
        >
          <Text style={[typeScale.bodyMedium, { color: colors.onSurface }]}>{example.japanese}</Text>
          {example.english != null && example.english !== "" && (
            <Text style={[typeScale.bodySmall, styles.english, { color: colors.onSurfaceVariant }]}>
              {example.english}
            </Text>
          )}
        </View>
      ))}
    </View>
  );
}

/**
 * The corpus's sentences for `term`, shortest first, read on the device. `examples` is null while
 * the read is unanswered and stays null when it failed; a null or empty term has none.
 */
export function useExampleSentences(term: string | null): {
  examples: GatenDict.SentenceExample[] | null;
  failed: boolean;
} {
  const [answer, setAnswer] = useState<{
    term: string;
    examples: GatenDict.SentenceExample[] | null;
    failed: boolean;
  } | null>(null);

  useEffect(() => {
    if (term == null || term.length === 0) return;
    let cancelled = false;
    setAnswer(null);
    void GatenDict.lookupExamples(term)
      .then((examples) => {
        if (!cancelled) setAnswer({ term, examples, failed: false });
      })
      .catch((error: unknown) => {
        if (!cancelled) {
          setAnswer({ term, examples: null, failed: true });
          console.warn("Could not read example sentences", error);
        }
      });
    return () => {
      cancelled = true;
    };
  }, [term]);

  if (term == null || term.length === 0) return { examples: [], failed: false };
  // An answer for the previous term is not an answer for this one.
  return answer?.term === term ? answer : { examples: null, failed: false };
}

/** The list, or the one line that says why there is none yet. */
export function ExampleSentencesBody({
  examples,
  failed,
  failedMessage,
}: {
  examples: readonly ExampleLine[] | null;
  failed: boolean;
  /** A read failure is not an empty corpus: it says so, and what the reader can do here. */
  failedMessage: string;
}) {
  const { colors } = useTheme();
  if (failed) {
    return <Text style={[typeScale.bodyMedium, styles.state, { color: colors.error }]}>{failedMessage}</Text>;
  }
  if (examples === null) {
    return <LoadingLine text="Finding examples" size="medium" style={styles.state} />;
  }
  if (examples.length === 0) {
    return (
      <Text style={[typeScale.bodyMedium, styles.state, { color: colors.onSurfaceVariant }]}>
        No example sentences found for this word.
      </Text>
    );
  }
  return <ReferenceExampleList examples={examples} />;
}

const styles = StyleSheet.create({
  row: { paddingVertical: spacing.m },
  english: { marginTop: spacing.xs },
  state: { marginTop: spacing.m },
});
