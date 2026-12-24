/**
 * Gaten
 * Copyright (C) 2026 Anurag Raut
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

/**
 * What a WaniKani review and a lesson quiz show about an answer, shared so the two read the same: the
 * note a refused entry earns, the "Show answer" disclosure with its tabs, and what a subject is built
 * from.
 */
import React, {useMemo, useState} from "react";
import {StyleSheet, Text, View} from "react-native";
import {spacing, typeScale} from "../tokens";
import {useTheme} from "../theme";
import {Collapsible, DisclosureChevron} from "../Collapsible";
import {PressableScale} from "../PressableScale";
import {
  ReferenceBody,
  ReferenceReading,
  ReferenceSection,
  ReferenceTile,
  ReferenceTileGroup,
} from "../reference/ReferenceText";
import {ReferenceMeanings} from "../reference/ReferenceMeanings";
import {ReferenceExampleList} from "../reference/ReferenceExamples";
import {PronunciationButton} from "./PronunciationButton";
import {DETAIL_TAB_LABELS, defaultDetailTab, detailTabs, type DetailTab} from "./wanikani-detail-tabs";
import type {WaniKaniComponent, WaniKaniReviewItem} from "../../native/GatenWaniKani";

/** What the details read from a subject; a lesson item also names what it is built from. */
type AnswerSubject = Pick<
  WaniKaniReviewItem,
  | "subjectId"
  | "type"
  | "meanings"
  | "primaryMeaning"
  | "readings"
  | "primaryReading"
  | "audios"
  | "meaningMnemonic"
  | "readingMnemonic"
  | "contextSentences"
> & {components?: WaniKaniComponent[]};

/** The quiet line saying why an entry was refused rather than judged. */
export function AnswerRefusal({text}: {text: string | null}) {
  const {colors} = useTheme();
  return (
    <Text accessibilityLiveRegion="polite" style={[styles.refused, {color: colors.onSurfaceVariant}]}>
      {text ?? "Remove invalid characters"}
    </Text>
  );
}

/** A kanji's radicals or a word's kanji, as pills; nothing when none of them can be drawn. */
export function WaniKaniComposition({
  type,
  components,
  topGap,
}: {
  type: AnswerSubject["type"];
  components: WaniKaniComponent[];
  topGap?: number;
}) {
  const drawable = components.filter(
    (component) => component.character != null || component.name != null
  );
  if (type === "radical" || drawable.length === 0) return null;
  return (
    <ReferenceSection
      title={type === "kanji" ? "Radical composition" : "Kanji composition"}
      topGap={topGap}
    >
      <ReferenceTileGroup>
        {drawable.map((component) => (
          <ReferenceTile
            key={component.id}
            glyph={component.character}
            name={component.name ?? ""}
          />
        ))}
      </ReferenceTileGroup>
    </ReferenceSection>
  );
}

/**
 * The expanded answer behind "Show answer": the meaning or reading the subject carries, its mnemonic,
 * or its example sentences. Only what the subject actually has is offered, so a radical never grows a
 * fabricated reading and a subject without examples never grows a context tab.
 */
function DetailBody({item, tab}: {item: AnswerSubject; tab: DetailTab}) {
  if (tab === "reading") {
    return (
      <View style={styles.detailBlock}>
        <ReferenceSection title="Reading" topGap={0}>
          <ReferenceReading readings={item.readings}>
            <PronunciationButton
              subjectId={item.subjectId}
              reading={item.primaryReading}
              audios={item.audios}
            />
          </ReferenceReading>
          {item.readingMnemonic !== "" && <ReferenceBody>{item.readingMnemonic}</ReferenceBody>}
        </ReferenceSection>
      </View>
    );
  }
  if (tab === "context") {
    return (
      <View style={styles.detailBlock}>
        <ReferenceExampleList examples={item.contextSentences} />
      </View>
    );
  }
  const alternates = item.meanings.filter((meaning) => meaning !== item.primaryMeaning);
  return (
    <View style={styles.detailBlock}>
      <ReferenceSection title="Meaning" topGap={0}>
        <ReferenceMeanings meanings={[item.primaryMeaning, ...alternates]} />
        {item.meaningMnemonic !== "" && <ReferenceBody>{item.meaningMnemonic}</ReferenceBody>}
      </ReferenceSection>
      {item.components != null && (
        <WaniKaniComposition type={item.type} components={item.components} />
      )}
    </View>
  );
}

/**
 * The "Show answer" disclosure. It starts hidden — a wrong answer never opens it for the reader — and
 * opens on the part being asked; a manual tab choice then holds. A caller keys it by its prompt, so
 * the next one starts hidden again.
 */
export function WaniKaniAnswerDetails({
  item,
  part,
}: {
  item: AnswerSubject;
  part: "meaning" | "reading";
}) {
  const {colors} = useTheme();
  const [revealed, setRevealed] = useState(false);
  const [activeTab, setActiveTab] = useState<DetailTab>(() => defaultDetailTab(part, item));
  const tabs = useMemo(() => detailTabs(item), [item]);
  return (
    <>
      <PressableScale
        accessibilityRole="button"
        accessibilityState={{expanded: revealed}}
        accessibilityLabel={revealed ? "Hide answer" : "Show answer"}
        onPress={() => setRevealed((open) => !open)}
        style={styles.revealRow}
      >
        <Text style={[styles.revealLabel, {color: colors.onSurface}]}>
          {revealed ? "Hide answer" : "Show answer"}
        </Text>
        <DisclosureChevron expanded={revealed} size={20} color={colors.onSurfaceVariant} />
      </PressableScale>
      <Collapsible expanded={revealed}>
        {tabs.length > 1 && (
          <View style={[styles.tabRow, {borderBottomColor: colors.outlineVariant}]}>
            {tabs.map((tab) => {
              const selected = tab === activeTab;
              return (
                <PressableScale
                  key={tab}
                  accessibilityRole="tab"
                  accessibilityState={{selected}}
                  onPress={() => setActiveTab(tab)}
                  style={styles.tabCell}
                >
                  <Text
                    style={[
                      styles.tabLabel,
                      {
                        color: selected ? colors.onSurface : colors.onSurfaceVariant,
                        fontWeight: selected ? "700" : "500",
                      },
                    ]}
                  >
                    {DETAIL_TAB_LABELS[tab]}
                  </Text>
                  {selected && <View style={[styles.tabUnderline, {backgroundColor: colors.accent}]} />}
                </PressableScale>
              );
            })}
          </View>
        )}
        {/* Keyed by subject so the next one starts with its meanings collapsed. */}
        <DetailBody key={item.subjectId} item={item} tab={activeTab} />
      </Collapsible>
    </>
  );
}

const styles = StyleSheet.create({
  revealRow: {
    flexDirection: "row",
    alignItems: "center",
    justifyContent: "space-between",
    minHeight: 52,
  },
  revealLabel: {...typeScale.labelMedium},
  refused: {...typeScale.bodySmall, marginTop: spacing.s, textAlign: "center"},
  tabRow: {flexDirection: "row", alignItems: "stretch", minHeight: 50, borderBottomWidth: 1},
  tabCell: {flex: 1, minWidth: 0, alignItems: "center", justifyContent: "center"},
  tabLabel: {...typeScale.bodySmall},
  tabUnderline: {position: "absolute", bottom: 0, width: "70%", height: 3, borderRadius: 2},
  detailBlock: {paddingVertical: spacing.l},
});
