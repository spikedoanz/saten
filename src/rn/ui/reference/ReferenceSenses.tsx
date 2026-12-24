/**
 * Gaten
 * Copyright (C) 2026 Anurag Raut
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

/**
 * A dictionary word's meanings, the one way every surface that shows a dictionary word draws them:
 * the word page, the lookup sheet's entry and the Anki vocabulary answer, whose cards Gaten made
 * from the same dictionary.
 */
import React, { useState } from "react";
import { StyleSheet, Text, View } from "react-native";
import { Collapsible } from "../Collapsible";
import {
  capitaliseGloss,
  hiddenSenseCount,
  MEANING_PREVIEW_SENSES,
  senseLines,
  sensesCaption,
} from "../search/meaningList";
import { useTheme } from "../theme";
import { spacing, typeScale } from "../tokens";
import { ReferenceExpandToggle } from "./ReferenceExpandToggle";
import {
  GlossText,
  ReferenceBulletList,
  ReferenceBulletRow,
  ReferenceSection,
  ReferenceValue,
} from "./ReferenceText";

/**
 * The meanings as a tidy list: one row per sense, the sense's first synonym as the row's lead in
 * the reader's accent, its other synonyms as a bulleted sub-list under that lead, and any
 * parenthetical note inside a gloss dimmed in place. A parenthetical is a remark about the meaning,
 * not the meaning, so it reads quieter without being moved out of the sentence it belongs to.
 *
 * Rows are numbered, and the sense count is stated, only when the entry has more than one sense: a
 * single-sense word is its own definition, so it drops the number and the indent with it. Up to
 * four senses show in full; a longer list shows the first three and puts the rest behind the toggle
 * that ends the list.
 */
export function MeaningSection({
  glosses,
  partsOfSpeech,
  ruled = true,
}: {
  /** One element per sense, its synonyms joined with ", " as the dictionary joins them. */
  glosses: string[];
  partsOfSpeech: string[];
  /** A page's own section: padded and closed by a rule. The Anki answer places it unruled. */
  ruled?: boolean;
}) {
  const { colors } = useTheme();
  const [expanded, setExpanded] = useState(false);
  const senses = senseLines(glosses);
  // The count and the number column answer the same question, so they share one answer.
  const numbered = senses.length > 1;
  const hidden = hiddenSenseCount(senses.length);
  const collapsible = hidden > 0;
  const meaningRows = senses.map((synonyms, senseIndex) => (
    <View
      key={`sense-${senseIndex}`}
      accessible
      // The row reads as one statement: its number when it has one, then the synonyms as the
      // dictionary joins them.
      accessibilityLabel={numbered ? `${senseIndex + 1}. ${synonyms.join(", ")}` : synonyms.join(", ")}
      style={[
        styles.row,
        // The heading already separates the list from what is above it, so only the rows after the
        // first carry a hairline.
        senseIndex === 0 ? styles.rowFirst : { borderTopWidth: 1, borderTopColor: colors.outlineVariant },
      ]}
    >
      {numbered && (
        <Text style={[typeScale.labelMedium, styles.number, { color: colors.onSurfaceVariant }]}>
          {senseIndex + 1}
        </Text>
      )}
      <View style={styles.content}>
        {/* The first synonym is the row's value, drawn in the accent as every meaning in the app
            is; the others are the dictionary's alternatives to it, so they sit under it. */}
        <ReferenceValue style={numbered ? styles.leadNumbered : undefined}>
          <GlossText>{capitaliseGloss(synonyms[0])}</GlossText>
        </ReferenceValue>
        {synonyms.length > 1 && (
          <ReferenceBulletList>
            {synonyms.slice(1).map((synonym, synonymIndex) => (
              <ReferenceBulletRow key={`${senseIndex}-${synonymIndex}`}>
                <GlossText>{synonym}</GlossText>
              </ReferenceBulletRow>
            ))}
          </ReferenceBulletList>
        )}
      </View>
    </View>
  ));
  return (
    <View style={ruled && [styles.ruled, { borderBottomColor: colors.outlineVariant }]}>
      <ReferenceSection
        title={sensesCaption(senses.length)}
        topGap={0}
        trailing={
          numbered ? (
            <Text style={[typeScale.bodySmall, { color: colors.onSurfaceVariant }]}>
              {`${senses.length} meanings`}
            </Text>
          ) : undefined
        }
      >
        {senses.length === 0 ? (
          <Text style={[typeScale.bodyMedium, { color: colors.onSurfaceVariant }]}>
            The dictionary has no gloss for this entry.
          </Text>
        ) : (
          <>
            {/* Four senses or fewer show whole; only a longer list is worth opening. */}
            {collapsible ? meaningRows.slice(0, MEANING_PREVIEW_SENSES) : meaningRows}
            {collapsible && (
              <Collapsible expanded={expanded}>{meaningRows.slice(MEANING_PREVIEW_SENSES)}</Collapsible>
            )}
          </>
        )}
        {collapsible && (
          <ReferenceExpandToggle
            expanded={expanded}
            hidden={hidden}
            noun={["meaning", "meanings"]}
            onPress={() => setExpanded((value) => !value)}
          />
        )}
      </ReferenceSection>
      {partsOfSpeech.length > 0 && (
        <ReferenceSection title="Part of speech" topGap={spacing.l}>
          <Text style={[typeScale.bodyMedium, { color: colors.onSurfaceVariant }]}>
            {partsOfSpeech.join(" / ")}
          </Text>
        </ReferenceSection>
      )}
    </View>
  );
}

const styles = StyleSheet.create({
  ruled: { paddingVertical: spacing.l, borderBottomWidth: 1 },
  // A sense: the number and the content side by side. The 14 dp rhythm is the list's own, between
  // the spacing scale's 12 and 16.
  row: { flexDirection: "row", gap: 14, paddingVertical: 12 },
  // The first row hangs straight off the heading, with no rule between them.
  rowFirst: { paddingTop: 0 },
  // The number column: a gutter so every lead starts on the same edge, the digits set on the line's
  // own baseline rather than its box. A floor, not a width, so large text is never clipped.
  number: { minWidth: 20, paddingTop: 3, fontVariant: ["tabular-nums"] },
  // The content column shrinks instead of widening the row. React Native has no `overflow-wrap`, so
  // a long gloss wraps inside this column rather than pushing past the section's edge.
  content: { flex: 1, minWidth: 0 },
  // The lead of a numbered row: the value role's semi-bold at titleLarge's smaller size, so a lead
  // reads at one weight whether the entry has one sense or many.
  leadNumbered: { ...typeScale.titleLarge, fontWeight: typeScale.valueLarge.fontWeight },
});
