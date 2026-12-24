/**
 * Gaten
 * Copyright (C) 2026 Anurag Raut
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

/**
 * A WaniKani subject's accepted meanings as a list, in the word detail page's manner: the primary
 * meaning is the lead in the accent, the others sit under it as a bulleted list, and a long list
 * shows the first few with the rest behind a "Show N more" toggle. A subject with a dozen accepted
 * answers then reads as one meaning with alternatives instead of a wall of accent text. Dictionary
 * words, which have senses rather than one answer, use `ReferenceSenses`.
 */
import React, { useState } from "react";
import { View } from "react-native";
import { Collapsible } from "../Collapsible";
import { ALTERNATE_PREVIEW, hiddenAlternateCount } from "../search/meaningList";
import { ReferenceExpandToggle } from "./ReferenceExpandToggle";
import { GlossText, ReferenceBulletList, ReferenceBulletRow, ReferenceValue } from "./ReferenceText";

export function ReferenceMeanings({ meanings }: { meanings: string[] }) {
  const [expanded, setExpanded] = useState(false);
  const [primary, ...alternates] = meanings;
  if (primary == null) return null;
  const hidden = hiddenAlternateCount(alternates.length);
  const collapsible = hidden > 0;
  const rows = alternates.map((meaning, index) => (
    <ReferenceBulletRow key={index}>
      <GlossText>{meaning}</GlossText>
    </ReferenceBulletRow>
  ));
  return (
    <View accessible={!collapsible} accessibilityLabel={collapsible ? undefined : meanings.join(", ")}>
      <ReferenceValue>
        <GlossText>{primary}</GlossText>
      </ReferenceValue>
      {alternates.length > 0 && (
        <ReferenceBulletList>
          {collapsible ? rows.slice(0, ALTERNATE_PREVIEW) : rows}
          {collapsible && <Collapsible expanded={expanded}>{rows.slice(ALTERNATE_PREVIEW)}</Collapsible>}
        </ReferenceBulletList>
      )}
      {collapsible && (
        <ReferenceExpandToggle
          expanded={expanded}
          hidden={hidden}
          onPress={() => setExpanded((value) => !value)}
        />
      )}
    </View>
  );
}
