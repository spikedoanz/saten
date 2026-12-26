/**
 * Saten
 * Copyright (C) 2026 Anurag Raut
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

import React from "react";
import {useWindowDimensions} from "react-native";
import Svg, {G, Path} from "react-native-svg";
import {useTheme} from "../theme";
import {brandHeadingScale, TAB_HEADING_GLYPHS, TAB_HEADING_METRICS} from "../tabHeadingGlyphs";

const WORDMARK_LETTERS = ["S", "a", "t", "e", "n"] as const;
const WORDMARK_INK = {light: "#17171A", dark: "#F5F5F6"} as const;

const WORDMARK_LAYOUT = (() => {
  const {gap} = TAB_HEADING_METRICS;
  let x = 0;
  const items = WORDMARK_LETTERS.map((ch, idx) => {
    const glyph = TAB_HEADING_GLYPHS[ch];
    const item = {ch, x, glyph};
    x += glyph.w + (idx < WORDMARK_LETTERS.length - 1 ? gap : 0);
    return item;
  });
  return {items, width: x};
})();

const WORDMARK_VIEWBOX = `0 ${TAB_HEADING_METRICS.boxTop} ${WORDMARK_LAYOUT.width} ${
  TAB_HEADING_METRICS.boxBottom - TAB_HEADING_METRICS.boxTop
}`;

/**
 * The height of the box the mark is drawn in at [fontScale] — the tab headings' own line box.
 */
export function wordmarkLineHeight(fontScale: number): number {
  return TAB_HEADING_METRICS.lineHeightDp * fontScale;
}

/** Draws the Saten wordmark at the shared brand-heading scale, in the tab headings' line box. */
export function SatenWordmark() {
  const {dark} = useTheme();
  const {fontScale} = useWindowDimensions();
  const scale = brandHeadingScale(fontScale);
  const ink = dark ? WORDMARK_INK.dark : WORDMARK_INK.light;
  return (
    <Svg
      width={WORDMARK_LAYOUT.width * scale}
      height={wordmarkLineHeight(fontScale)}
      viewBox={WORDMARK_VIEWBOX}
    >
      {WORDMARK_LAYOUT.items.map(({ch, x, glyph}) => (
        <G key={ch} transform={`translate(${x} 0)`}>
          <Path
            d={glyph.d}
            fill={ink}
            fillRule="evenodd"
            {...(glyph.stroke > 0
              ? {stroke: ink, strokeWidth: glyph.stroke, strokeLinejoin: "round" as const}
              : null)}
          />
        </G>
      ))}
    </Svg>
  );
}
