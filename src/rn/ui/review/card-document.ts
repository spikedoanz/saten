import {APP_FONT, spacing, typeScale} from "../tokens";

const CARD_FONT_HOST = "https://fonts.gaten.invalid";

const CARD_FONT_FILES: Array<[weight: number, file: string]> = [
  [400, "plex-400.ttf"],
  [500, "plex-500.ttf"],
  [600, "plex-600.ttf"],
  [700, "plex-700.ttf"],
];

const DEFAULT_CONTENT_WIDTH = 336;
const MIN_CONTENT_WIDTH = 240;
const SHORT_WORD_MAX_UNITS = 7;
const LONG_WORD_MAX_UNITS = 12;
const SENTENCE_HEIGHT_BUDGET = 72;
const SENTENCE_LINE_HEIGHT = 1.55;
const NARROW_CHAR_WEIGHT = 0.55;

let cardFontCssCache: string | null = null;

function cardFontCss(): string {
  if (cardFontCssCache != null) return cardFontCssCache;
  const faces = CARD_FONT_FILES.map(
    ([weight, file]) =>
      `@font-face{font-family:"${APP_FONT}";font-style:normal;font-weight:${weight};` +
      `src:url("${CARD_FONT_HOST}/${file}") format("truetype")}`
  ).join("");
  cardFontCssCache = faces + `#content,#content *{font-family:"${APP_FONT}" !important}`;
  return cardFontCssCache;
}

export function stripMediaTags(html: string): string {
  return html.replace(/\[(?:sound|anki:play):[^\]]*\]/g, "");
}

function isSentenceMarkup(html: string): boolean {
  return /\bclass\s*=\s*["'][^"']*\bsentence\b/i.test(html);
}

function decodeHtmlEntities(text: string): string {
  return text
    .replace(/&nbsp;/gi, " ")
    .replace(/&amp;/gi, "&")
    .replace(/&lt;/gi, "<")
    .replace(/&gt;/gi, ">")
    .replace(/&quot;/gi, '"')
    .replace(/&#39;|&apos;/gi, "'")
    .replace(/&#x[\da-f]+;|&#\d+;/gi, "a");
}

export function measureVisibleText(html: string): {units: number; lineBreaks: number} {
  const cleaned = stripMediaTags(html)
    .replace(/<(?:style|script|rt|rp)\b[^>]*>[\s\S]*?<\/(?:style|script|rt|rp)>/gi, "")
    .replace(/<br\s*\/?>/gi, "\n")
    .replace(/<\/(?:div|p|li|tr|h[1-6])>/gi, "\n")
    .replace(/<[^>]*>/g, "");
  const lines = decodeHtmlEntities(cleaned)
    .split("\n")
    .map((line) => line.replace(/\s+/g, " ").trim())
    .filter((line) => line.length > 0);
  if (lines.length === 0) return {units: 0, lineBreaks: 0};
  let units = 0;
  for (const line of lines) {
    for (const ch of line) {
      const code = ch.codePointAt(0) ?? 0;
      units += code >= 0x1100 ? 1 : NARROW_CHAR_WEIGHT;
    }
  }
  return {units, lineBreaks: lines.length - 1};
}

export function frontTypography(
  html: string,
  contentWidth = DEFAULT_CONTENT_WIDTH
): {size: number; lineHeight: number; sentence: boolean} {
  const display = typeScale.displayMedium;
  const maxSentenceSize = typeScale.glyphMedium.fontSize;
  const minSentenceSize = typeScale.labelLarge.fontSize;
  const width = Math.max(MIN_CONTENT_WIDTH, contentWidth);
  const {units, lineBreaks} = measureVisibleText(html);
  const hasSentenceClass = isSentenceMarkup(html);

  if (units === 0) {
    return {
      size: display.fontSize,
      lineHeight: display.lineHeight / display.fontSize,
      sentence: hasSentenceClass,
    };
  }

  if (!hasSentenceClass && lineBreaks === 0 && units <= SHORT_WORD_MAX_UNITS) {
    return {
      size: display.fontSize,
      lineHeight: display.lineHeight / display.fontSize,
      sentence: false,
    };
  }

  if (!hasSentenceClass && lineBreaks === 0 && units <= LONG_WORD_MAX_UNITS) {
    const fitted = Math.min(display.fontSize, Math.max(maxSentenceSize, Math.floor(width / units)));
    return {
      size: fitted,
      lineHeight: display.lineHeight / display.fontSize,
      sentence: false,
    };
  }

  const breakCost = Math.max(1, Math.round(width / maxSentenceSize));
  const effectiveUnits = units + lineBreaks * breakCost;
  const raw = Math.sqrt((width * SENTENCE_HEIGHT_BUDGET) / (effectiveUnits * SENTENCE_LINE_HEIGHT));
  const size = Math.max(minSentenceSize, Math.min(maxSentenceSize, Math.round(raw)));
  return {
    size,
    lineHeight: SENTENCE_LINE_HEIGHT,
    sentence: true,
  };
}

export function cardRule(
  front: boolean,
  divider: string,
  html = "",
  contentWidth = DEFAULT_CONTENT_WIDTH
): string {
  if (!front) {
    return (
      "html,body,.card{height:auto !important;min-height:0 !important}" +
      `#content{height:auto !important;min-height:0 !important;font-size:${typeScale.bodyMedium.fontSize}px;` +
      `line-height:${typeScale.bodyMedium.lineHeight / typeScale.bodyMedium.fontSize};font-weight:${typeScale.bodyMedium.fontWeight}}` +
      `#content hr#answer{border:0;border-top:1px solid ${divider};margin:${spacing.s}px 0}`
    );
  }
  const typography = frontTypography(html, contentWidth);
  return `#content{text-align:center;font-size:${typography.size}px;line-height:${typography.lineHeight}}`;
}

export function cardDocument(
  css: string,
  html: string,
  ord: number,
  onSurface: string,
  canvas: string,
  divider: string,
  front: boolean,
  contentWidth = DEFAULT_CONTENT_WIDTH,
  accent = onSurface
): string {
  const typography = front ? frontTypography(html, contentWidth) : null;
  const sideRule = cardRule(front, divider, html, contentWidth);
  const weightRule =
    typography == null
      ? ""
      : typography.sentence
        ? `#content,#content *{font-weight:${typeScale.bodyMedium.fontWeight} !important}` +
          `#content b,#content strong{font-weight:${typeScale.titleLarge.fontWeight} !important}`
        : `#content,#content *{font-weight:${typeScale.displayMedium.fontWeight} !important}`;
  return (
    '<!doctype html><html><head><meta charset="utf-8">' +
    '<meta name="viewport" content="width=device-width, initial-scale=1">' +
    `<style>html,body,.card{background-color:${canvas} !important;margin:0;padding:0}` +
    "#content,#content>*{background-color:transparent !important}" +
    "body{overflow-wrap:break-word}" +
    `#content{padding:0}${sideRule}` +
    `.sentence b,.sentence strong{font-weight:${typeScale.titleLarge.fontWeight};text-decoration:underline;text-underline-offset:0.16em}` +
    "img,video{max-width:100%}</style>" +
    `<style>${css}</style>` +
    `<style>#content,#content *{color:${onSurface} !important}` +
    `#content .sentence b,#content .sentence strong,#content .sentence b *,#content .sentence strong *{color:${accent} !important;text-decoration-color:${accent} !important}` +
    weightRule +
    `${cardFontCss()}</style></head>` +
    `<body class="card card${ord + 1}"><div id="content" dir="auto">${stripMediaTags(html)}</div></body></html>`
  );
}

export function sentenceImageDocument(
  filename: string,
  canvas: string,
  borderRadius: number
): string {
  const src = `https://media.gaten.invalid/${encodeURIComponent(filename)}`;
  return (
    '<!doctype html><html><head><meta charset="utf-8">' +
    '<meta name="viewport" content="width=device-width, initial-scale=1, maximum-scale=1">' +
    `<style>html,body{background-color:${canvas} !important;margin:0;padding:0;width:100%;max-width:100%;overflow:hidden;box-sizing:border-box}` +
    "body{padding:0 2px 1px}" +
    `img{display:block;margin:0 auto;max-width:100%;max-height:280px;width:auto;height:auto;border-radius:${borderRadius}px;box-sizing:border-box}</style></head>` +
    `<body><img src="${src}" alt=""></body></html>`
  );
}
