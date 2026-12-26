/**
 * Saten
 * Copyright (C) 2026 Anurag Raut
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

/**
 * The first-run artwork (v2): one persistent scene of three poses on a soft disc, driven by the single
 * scene clock the flow owns. In every pose the word is 言葉, reading ことば.
 *
 *  - Lookup (0): a screen card with 言葉 highlighted, a result card below it showing 言葉 · ことば
 *    with two meaning lines, and the floating trigger resting over the page beside the word: the
 *    Saten S button itself, not a search glyph.
 *  - Anki (1): three stacked flashcards, 言葉 large with ことば beneath, and a row of four answer
 *    pills of which the third ("Good") is filled with the accent.
 *  - WaniKani (2): a torii in neutral ink, a 言葉 card and a "Level 1" card with a short accent bar.
 *
 * The three compositions cross-fade and drift on the scene clock, and the disc behind them (faintly
 * tinted with the accent) stays put, so a step change and its reverse travel the same path. Every
 * colour is a theme role (`surface`, `outline`, `onSurface`) except the accent, which is the app's
 * default Indigo fixed per scheme (see `INDIGO_LIGHT` / `INDIGO_DARK`): light and dark repaint the
 * same geometry, the reader's accent choice does not apply here. The one drawn element that is
 * neither: the floating trigger's own mark, the black Saten G on its flat white disc, painted as the
 * button actually ships and so the same in both schemes.
 *
 * The lettering is the bundled IBM Plex Sans JP's own outlines (Medium for the kanji and kana,
 * SemiBold for "Level 1"), extracted from `app/src/main/res/font/ibm_plex_sans_jp_*.ttf` (unitsPerEm
 * 1000, y up). The bundled face is the full font, so 合, 点, が, て and ん are all present; no subset
 * is involved because the glyphs are drawn as paths, not rendered through a font at runtime.
 *
 * The whole artwork is decorative: hidden from screen readers and never a touch target.
 */
import React, {memo} from "react";
import Animated, {
  Extrapolation,
  interpolate,
  type SharedValue,
  useAnimatedProps,
  useAnimatedStyle,
  useDerivedValue,
  useReducedMotion,
  withSpring,
} from "react-native-reanimated";
import Svg, {Circle, G, Path, type PathProps, Rect} from "react-native-svg";
import {useTheme} from "../theme";
import {BLOB_BODY_SPRING, BLOB_SLOSH_SPRING, blobPath} from "./onboarding-blob";

/** The shared stage. Every scene is drawn in this box and scales with the flow's width. */
export const SCENE_WIDTH = 340;
/** The core stage is the disc: 176 dp across, so the artwork fits under a two-row step list. */
export const SCENE_HEIGHT = 176;

/** Breathing room above and below the disc; at rest the disc is centred in this taller zone. */
const HERO_PAD = 8;
const HERO_HEIGHT = SCENE_HEIGHT + HERO_PAD * 2;

/** The core's recede as the WaniKani form takes over; its complement is the anchor height. */
const CORE_RECEDE = 0.55;
const HERO_ANCHOR_HEIGHT = SCENE_HEIGHT * (1 - CORE_RECEDE);

/** The scene clock's three stops, one per setup page. */
const STOPS: number[] = [0, 1, 2];

/** Glyph outlines: advance width and path in font units (1000 per em, y up). */
const GLYPHS: Record<string, {w: number; d: string}> = {
  "言": {w: 1000, d: "M150 812L851 812L851 737L150 737ZM50 588L50 666L950 666L950 588ZM154 518L846 518L846 445L154 445ZM846 301L154 301L154 374L846 374ZM239 -80L148 -80L148 231L853 231L853 -80L762 -80L762 -36L239 -36ZM762 41L762 154L239 154L239 41Z"},
  "葉": {w: 1000, d: "M586 147Q632 109 723 79.5Q814 50 966 21L938 -57Q798 -24 727.5 -2.5Q657 19 610.5 49.5Q564 80 544 129L536 129L536 -77L448 -77L448 129L440 129Q420 80 376 49.5Q332 19 263.5 -3Q195 -25 62 -57L34 21Q180 50 267.5 79.5Q355 109 399 147L52 147L52 221L448 221L448 286L180 286L180 528L52 528L52 598L180 598L180 669L254 669L254 713L43 713L43 786L254 786L254 837L339 837L339 786L644 786L644 837L730 837L730 786L957 786L957 713L730 713L730 669L812 669L812 598L949 598L949 528L812 528L812 407L411 407L411 528L265 528L265 355L911 355L911 286L536 286L536 221L949 221L949 147ZM339 661L265 661L265 598L411 598L411 669L496 669L496 598L727 598L727 661L644 661L644 713L339 713ZM496 469L727 469L727 528L496 528Z"},
  "こ": {w: 1000, d: "M226 719Q399 727 547 727Q666 727 804 722L802 618Q677 624 544 624Q381 624 230 614ZM159 193Q159 244 185.5 297Q212 350 262 400L346 346Q264 261 264 201Q264 147 329 118Q394 89 524 89Q603 89 686 96.5Q769 104 842 119L854 19Q786 4 696.5 -4Q607 -12 524 -12Q340 -12 249.5 41Q159 94 159 193Z"},
  "と": {w: 1000, d: "M848 -7Q671 -30 513 -30Q328 -30 240.5 22.5Q153 75 153 183Q153 256 212 321.5Q271 387 387 442Q364 504 352.5 591Q341 678 341 806L448 806L448 764Q448 580 481 481Q619 533 805 570L825 474Q636 435 509 387.5Q382 340 319.5 288.5Q257 237 257 186Q257 125 316 96.5Q375 68 510 68Q668 68 839 94Z"},
  "ば": {w: 1000, d: "M936 840Q972 765 996 688L934 668Q900 766 872 821ZM817 635Q793 714 758 788L824 807Q862 722 883 655ZM739 239Q830 196 925 114L871 38Q801 103 739 139L739 109Q739 37 690 -1.5Q641 -40 549 -40Q462 -40 412 3Q362 46 362 120Q362 196 410.5 241Q459 286 548 286Q598 286 646 273L646 500Q515 500 367 505L369 599Q489 592 646 592L646 781L739 781L739 593Q818 595 897 602L900 509Q794 503 739 501ZM344 288Q298 194 277.5 135Q257 76 253 26Q252 1 255 -26L152 -36Q118 142 118 307Q118 527 173 780L270 768Q242 643 227.5 521.5Q213 400 213 302Q213 188 218 138L225 138Q230 186 241 229Q252 272 276 324ZM646 182Q593 199 545 199Q501 199 477.5 178.5Q454 158 454 122Q454 86 479 67Q504 48 550 48Q599 48 622.5 65.5Q646 83 646 122Z"},
  "L": {w: 545, d: "M510 117V0H88V733H220V117Z"},
  "e": {w: 584, d: "M42 274Q42 360 72.0 425.0Q102 490 159.5 525.0Q217 560 295 560Q376 560 431.5 523.5Q487 487 514.5 425.0Q542 363 542 285V242H176V227Q176 164 211.0 127.0Q246 90 311 90Q358 90 392.5 110.5Q427 131 453 167L523 91Q490 43 431.5 15.0Q373 -13 299 -13Q219 -13 161.5 22.0Q104 57 73.0 122.0Q42 187 42 274ZM176 321H408V331Q408 392 378.5 427.5Q349 463 296 463Q242 463 209.0 426.0Q176 389 176 329Z"},
  "v": {w: 546, d: "M349 0H196L13 547H140L219 304L271 113H279L332 304L411 547H533Z"},
  "l": {w: 306, d: "M209 0Q144 0 111.5 33.0Q79 66 79 127V777H207V102H280V0Z"},
  "1": {w: 630, d: "M596 107V0H96V107H297V638H288L125 451L44 520L226 733H428V107Z"}
};

/** Width of [text] at [size], in stage units. */
function textWidth(text: string, size: number): number {
  let w = 0;
  for (const ch of text) w += (GLYPHS[ch]?.w ?? 260) * (size / 1000);
  return w;
}

/**
 * [text] as outlines: left edge (or centre, with `anchor="middle"`) at [x], alphabetic baseline at
 * [y], em height [size]. Each glyph is one path under a `translate scale(s -s)` that flips the font's
 * y-up outlines onto the canvas.
 */
function Glyphs({
  text,
  x,
  y,
  size,
  fill,
  opacity = 1,
  anchor = "start",
}: {
  text: string;
  x: number;
  y: number;
  size: number;
  fill: string;
  opacity?: number;
  anchor?: "start" | "middle";
}) {
  const s = size / 1000;
  let pen = anchor === "middle" ? x - textWidth(text, size) / 2 : x;
  const parts: React.ReactNode[] = [];
  [...text].forEach((ch, i) => {
    const g = GLYPHS[ch];
    if (!g) {
      pen += 260 * s; // a space
    } else {
      parts.push(<Path key={i} d={g.d} transform={`translate(${pen.toFixed(2)} ${y}) scale(${s} ${-s})`} />);
      pen += g.w * s;
    }
  });
  return (
    <G fill={fill} fillOpacity={opacity}>
      {parts}
    </G>
  );
}

/** One decorative layer: a full-stage box whose whole content moves and fades as a unit. */
const LAYER_STYLE = {position: "absolute" as const, left: 0, top: 0, width: SCENE_WIDTH, height: SCENE_HEIGHT};

function Layer({style, children}: {style?: object; children: React.ReactNode}) {
  return (
    <Animated.View
      style={[LAYER_STYLE, style]}
      pointerEvents="none"
      accessible={false}
      accessibilityElementsHidden
      importantForAccessibility="no-hide-descendants"
    >
      <Svg
        width={SCENE_WIDTH}
        height={SCENE_HEIGHT}
        viewBox={`0 0 ${SCENE_WIDTH} ${SCENE_HEIGHT}`}
        fill="none"
        strokeLinecap="round"
        strokeLinejoin="round"
      >
        {children}
      </Svg>
    </Animated.View>
  );
}

/**
 * The artwork follows light/dark but not the reader's accent: onboarding is shown with the app's
 * default Indigo, so its tones are fixed. Hex values are IndigoLight / IndigoDark in
 * app/src/main/java/com/saten/app/ui/theme/Color.kt (primary, and the onPrimary ink that reads on it).
 *
 * `toriiInk` is the one neutral the WaniKani scene draws its torii in. It is fixed per scheme rather
 * than read from `colors.outline`, because that outline is near the disc's own tone on the device
 * theme (its contrast against the composited disc is ~1:1, so the gate vanished). Each value below is
 * a muted neutral picked to clear 3:1 non-text contrast against that disc — the light disc composites
 * to ~#EAE9F6, the dark to ~#22242E — while staying quieter than the cards' near-full-strength ink.
 */
// Candidate gate colours (light / dark, all >= 3:1 on the disc): soft Indigo #7871D8 / #717AAA,
// neutral #3A3A44 / #C9C9D2, vermilion #C4523F / #E0806E.
const INDIGO_LIGHT = {accent: "#4338CA", onAccent: "#FFFFFF", toriiInk: "#7871D8"};
const INDIGO_DARK = {accent: "#A5B4FC", onAccent: "#111111", toriiInk: "#717AAA"};

function useIndigo() {
  const {dark} = useTheme();
  return dark ? INDIGO_DARK : INDIGO_LIGHT;
}

/** The liquid blob, faintly tinted with the accent over the surface variant. */
const REST_BLOB = blobPath(0, 0, 0);
const AnimatedBlobPath = Animated.createAnimatedComponent(Path);

function Disc({scene}: {scene: SharedValue<number>}) {
  const {accent} = useIndigo();
  const {colors} = useTheme();
  const reducedMotion = useReducedMotion();
  // Two springs trail the page clock; the gaps they leave deform the blob like liquid. Reduced motion
  // follows the clock exactly, so the shape just snaps. At rest the spring stops and nothing runs.
  const body = useDerivedValue(() => (reducedMotion ? scene.value : withSpring(scene.value, BLOB_BODY_SPRING)));
  const slosh = useDerivedValue(() => (reducedMotion ? scene.value : withSpring(scene.value, BLOB_SLOSH_SPRING)));
  const outline = useDerivedValue(() => blobPath(scene.value, body.value, slosh.value));
  const baseProps = useAnimatedProps<PathProps>(() => ({d: outline.value}) as PathProps);
  const tintProps = useAnimatedProps<PathProps>(() => ({d: outline.value}) as PathProps);
  return (
    <>
      <AnimatedBlobPath d={REST_BLOB} fill={colors.surfaceVariant} fillOpacity={0.6} animatedProps={baseProps as never} />
      <AnimatedBlobPath d={REST_BLOB} fill={accent} fillOpacity={0.08} animatedProps={tintProps as never} />
    </>
  );
}

/** A card: surface fill, hairline outline. */
function Card({
  x,
  y,
  w,
  h,
  r = 7,
  rotate = 0,
  accentEdge = false,
  children,
}: {
  x: number;
  y: number;
  w: number;
  h: number;
  r?: number;
  rotate?: number;
  accentEdge?: boolean;
  children?: React.ReactNode;
}) {
  const {colors} = useTheme();
  const {accent} = useIndigo();
  return (
    <G transform={rotate ? `rotate(${rotate} ${x + w / 2} ${y + h / 2})` : undefined}>
      <Rect
        x={x}
        y={y}
        width={w}
        height={h}
        rx={r}
        fill={colors.surface}
        stroke={accentEdge ? accent : colors.outline}
        strokeOpacity={accentEdge ? 0.9 : 0.6}
        strokeWidth={1.2}
      />
      {children}
    </G>
  );
}

/** Placeholder text lines: quiet rules in the outline tone. */
function Lines({x, y, widths, gap = 6}: {x: number; y: number; widths: number[]; gap?: number}) {
  const {colors} = useTheme();
  const d = widths.map((w, i) => `M${x} ${y + i * gap}H${x + w}`).join("");
  return <Path d={d} stroke={colors.outline} strokeOpacity={0.55} strokeWidth={1.6} />;
}

/**
 * The floating trigger's mark: the Saten S mark, matching `app/src/main/res/drawable/ic_trigger_s.xml`.
 */
const TRIGGER_S =
  "M2.4 325.7H95.9Q97.8 352.5 114.9 368.1Q132 383.7 161.9 383.7Q192.5 383.7 209.9 369Q227.4 354.4 227.4 330.7Q227.4 311.4 215.5 298.9Q203.7 286.5 185.9 279.3Q168.2 272.1 137 263.4Q94.6 250.9 68.1 238.8Q41.7 226.6 22.7 202Q3.6 177.4 3.6 136.3Q3.6 97.6 23 69Q42.3 40.3 77.2 25Q112.1 9.8 157 9.8Q224.3 9.8 266.3 42.5Q308.4 75.2 312.8 133.8H216.8Q215.5 111.4 197.8 96.7Q180 82.1 150.7 82.1Q125.2 82.1 109.9 95.1Q94.6 108.2 94.6 133.2Q94.6 150.6 106.2 162.1Q117.7 173.7 134.8 180.8Q152 188 183.1 197.4Q225.5 209.8 252.3 222.3Q279.1 234.7 298.4 259.7Q317.7 284.6 317.7 325.1Q317.7 360 299.7 389.9Q281.6 419.8 246.7 437.6Q211.8 455.4 163.8 455.4Q118.3 455.4 81.9 439.8Q45.4 424.2 24.2 394.9Q3 365.6 2.4 325.7Z";

const TRIGGER_S_INK = {w: 320.1, h: 450.4, cx: 160.05, cy: 232.6};
const TRIGGER_DISC_R = 24; // 48 dp across
const TRIGGER_S_H = 26;

function TriggerButton({cx, cy}: {cx: number; cy: number}) {
  const scale = TRIGGER_S_H / TRIGGER_S_INK.h;
  const tx = cx - TRIGGER_S_INK.cx * scale;
  const ty = cy - TRIGGER_S_INK.cy * scale;
  return (
    <G>
      <Circle
        cx={cx}
        cy={cy}
        r={TRIGGER_DISC_R - 0.5}
        fill="#FFFFFF"
        stroke="#000000"
        strokeOpacity={0.14}
        strokeWidth={1}
      />
      <G transform={`translate(${tx.toFixed(2)} ${ty.toFixed(2)}) scale(${scale.toFixed(6)})`}>
        <Path
          d={TRIGGER_S}
          fill="#000000"
          stroke="#000000"
          strokeWidth={4.8}
          strokeLinejoin="round"
          fillRule="evenodd"
        />
      </G>
    </G>
  );
}

function LookupScene() {
  const {colors} = useTheme();
  const {accent, onAccent} = useIndigo();
  return (
    <>
      {/* The screen being read, with 言葉 highlighted. */}
      <Card x={102} y={36} w={104} h={72} r={8} rotate={-4}>
        <Lines x={112} y={46} widths={[40]} />
        <Rect
          x={112}
          y={54}
          width={50}
          height={20}
          rx={4}
          fill={accent}
          fillOpacity={0.12}
          stroke={accent}
          strokeWidth={1.4}
        />
        <Glyphs text="言葉" x={137} y={69} size={14} fill={colors.onSurface} anchor="middle" />
        {/* The reading cursor under the highlight. */}
        <Path d="M134 77.5H140M137 77.5V82.5M134 82.5H140" stroke={accent} strokeWidth={1.1} />
        <Lines x={112} y={88} widths={[84, 70]} />
        <Lines x={112} y={100} widths={[56]} />
      </Card>
      {/* The result card below it: 言葉 · ことば with two meaning lines. */}
      <Card x={134} y={92} w={96} h={50} r={8} accentEdge>
        <Glyphs text="言葉" x={143} y={110} size={12} fill={colors.onSurface} />
        <Glyphs text="ことば" x={170} y={110} size={8} fill={accent} />
        <Lines x={143} y={121} widths={[70, 52]} gap={7} />
      </Card>
      {/* The floating trigger over the page, beside the word it read. */}
      <TriggerButton cx={220} cy={64} />
    </>
  );
}

function AnkiScene() {
  const {colors} = useTheme();
  const {accent, onAccent} = useIndigo();
  const pills = [0, 1, 2, 3];
  return (
    <>
      {/* Three stacked flashcards. */}
      <Card x={122} y={32} w={100} h={72} r={8} rotate={-6} />
      <Card x={122} y={32} w={100} h={72} r={8} rotate={4} />
      <Card x={122} y={34} w={100} h={74} r={8}>
        <Glyphs text="言葉" x={172} y={78} size={28} fill={colors.onSurface} anchor="middle" />
        <Glyphs text="ことば" x={172} y={96} size={9} fill={accent} anchor="middle" />
      </Card>
      {/* Four answer pills; the third, "Good", is filled with the accent. */}
      {pills.map((i) => (
        <G key={i}>
          <Rect
            x={121 + i * 26}
            y={124}
            width={22}
            height={11}
            rx={5.5}
            fill={i === 2 ? accent : colors.surface}
            stroke={i === 2 ? accent : colors.outline}
            strokeOpacity={i === 2 ? 1 : 0.6}
            strokeWidth={1.2}
          />
          <Path
            d={`M${128 + i * 26} 129.5H${136 + i * 26}`}
            stroke={i === 2 ? onAccent : colors.outline}
            strokeOpacity={i === 2 ? 1 : 0.7}
            strokeWidth={1.5}
          />
        </G>
      ))}
    </>
  );
}

/** The WaniKani level card's progress fill, brightened by a real connection. */
const AnimatedBar = Animated.createAnimatedComponent(Rect);

function WaniKaniScene({success}: {success: SharedValue<number>}) {
  const {colors} = useTheme();
  const {accent, toriiInk} = useIndigo();
  const barProps = useAnimatedProps<PathProps>(() => ({fillOpacity: 0.85 + 0.15 * success.value}) as PathProps);
  const ink = toriiInk;
  return (
    <>
      {/* The torii: one flat colour, an upturned top beam, a second beam and two pillars. */}
      <Path d="M88 60 Q119 69 150 60 L147 67.5 Q119 74 91 67.5 Z" fill={ink} />
      <Rect x={91} y={77} width={56} height={4} rx={2} fill={ink} />
      <Path d="M97.2 70 H101.8 L102.4 129 H96.6 Z M137.2 70 H141.8 L142.4 129 H136.6 Z" fill={ink} />
      {/* A 言葉 card, and the Level 1 card with its short accent bar. */}
      <Card x={158} y={38} w={54} h={34} r={7} rotate={6}>
        <Glyphs text="言葉" x={185} y={61} size={17} fill={colors.onSurface} anchor="middle" />
      </Card>
      <Card x={152} y={84} w={66} h={40} r={7} rotate={-5} accentEdge>
        <Glyphs text="Level 1" x={161} y={101} size={9} fill={colors.onSurface} />
        <Rect x={161} y={108} width={48} height={5} rx={2.5} fill={colors.outline} fillOpacity={0.35} />
        <AnimatedBar
          x={161}
          y={108}
          width={20}
          height={5}
          rx={2.5}
          fill={accent}
          animatedProps={barProps as never}
        />
      </Card>
    </>
  );
}

/**
 * The persistent scene. [scene] is the flow's single clock, in page units (0 lookup, 1 Anki, 2
 * WaniKani); [entrance] is the first-run settle, 0 to 1; [formProgress] recedes the scene — and the
 * hero zone around it — to the small anchor the WaniKani token form leaves behind, 0 to 1; [success]
 * brightens the Level 1 progress bar when a WaniKani account is really connected. The component owns
 * its full layout height: the zone at rest, the core's own anchor once the form is up.
 *
 * Every layer's motion is a pure function of those values, so a step change and its reverse travel
 * the same path.
 */
/**
 * Memoised: the scene's props are the flow's long-lived shared values and one width, so a step
 * change re-renders the flow but not the ~60 SVG nodes inside this scene. Its poses already read
 * the scene clock on the UI thread; nothing here needs a React render per page change.
 */
export const OnboardingScene = memo(function OnboardingScene({
  width,
  scene,
  entrance,
  formProgress,
  success,
}: {
  width: number;
  scene: SharedValue<number>;
  entrance: SharedValue<number>;
  formProgress: SharedValue<number>;
  success: SharedValue<number>;
}) {
  const scale = width / SCENE_WIDTH;

  const boxStyle = useAnimatedStyle(() => ({
    height:
      interpolate(formProgress.value, [0, 1], [HERO_HEIGHT, HERO_ANCHOR_HEIGHT], Extrapolation.CLAMP) * scale,
    opacity: entrance.value,
    transform: [{translateY: (1 - entrance.value) * 10}],
  }));

  const innerStyle = useAnimatedStyle(() => ({
    transform: [{scale: scale * (1 - CORE_RECEDE * formProgress.value)}],
  }));

  // Each pose fades in and out around its own stop and drifts toward the pose it is leaving for.
  const lookupStyle = useAnimatedStyle(() => ({
    opacity: interpolate(scene.value, [0, 0.6], [1, 0], Extrapolation.CLAMP),
    transform: [{translateX: interpolate(scene.value, STOPS, [0, -14, -14], Extrapolation.CLAMP)}],
  }));
  const ankiStyle = useAnimatedStyle(() => ({
    opacity: interpolate(scene.value, [0.4, 1, 1.6], [0, 1, 0], Extrapolation.CLAMP),
    transform: [{translateX: interpolate(scene.value, [0, 1, 2], [14, 0, -14], Extrapolation.CLAMP)}],
  }));
  const wanikaniStyle = useAnimatedStyle(() => ({
    opacity: interpolate(scene.value, [1.4, 2], [0, 1], Extrapolation.CLAMP),
    transform: [{translateX: interpolate(scene.value, [1, 2], [14, 0], Extrapolation.CLAMP)}],
  }));

  return (
    <Animated.View style={[{width, alignItems: "center", justifyContent: "center"}, boxStyle]}>
      <Animated.View style={[{width: SCENE_WIDTH, height: SCENE_HEIGHT}, innerStyle]}>
        <Layer>
          <Disc scene={scene} />
        </Layer>
        <Layer style={lookupStyle}>
          <LookupScene />
        </Layer>
        <Layer style={ankiStyle}>
          <AnkiScene />
        </Layer>
        <Layer style={wanikaniStyle}>
          <WaniKaniScene success={success} />
        </Layer>
      </Animated.View>
    </Animated.View>
  );
});
