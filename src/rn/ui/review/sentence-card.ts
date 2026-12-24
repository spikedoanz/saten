import type {AnkiCardResult, AnkiPreferencesResult} from "../../native/GatenAnki";

export interface SentenceSegment {
  text: string;
  target: boolean;
}

export interface SentenceCard {
  segments: SentenceSegment[];
  image: string | null;
  expression: string;
  reading: string;
  meaning: string;
}

export interface SentencePiece {
  text: string;
  target: boolean;
  kanji: boolean;
}

export interface FuriganaSpan {
  start: number;
  end: number;
  reading: string;
}

export interface SentenceRuby {
  reading: string;
  pieces: SentencePiece[];
}

export type SentenceNode = SentencePiece | SentenceRuby;
export type SentenceUnit = SentencePiece[];
export type SentenceLine = SentenceUnit[];
export type SentenceFuriganaUnit = SentenceNode[];
export type SentenceFuriganaLine = SentenceFuriganaUnit[];

/** A headword split per character, each flagged when it is a Han character, so a tap can open that
 *  kanji's details the way a sentence's kanji do. */
export function headwordPieces(text: string): Array<{text: string; kanji: boolean}> {
  return Array.from(text, (ch) => ({text: ch, kanji: HAN_CODE_POINT.test(ch)}));
}

export function headwordRuns(text: string): Array<Array<{text: string; kanji: boolean}>> {
  return text
    .replace(/\r\n?/g, "\n")
    .split("\n")
    .map((line) => {
      const runs: Array<{text: string; kanji: boolean}> = [];
      for (const ch of line) {
        if (HAN_CODE_POINT.test(ch)) {
          runs.push({text: ch, kanji: true});
        } else {
          const prev = runs[runs.length - 1];
          if (prev != null && !prev.kanji) {
            prev.text += ch;
          } else {
            runs.push({text: ch, kanji: false});
          }
        }
      }
      return runs;
    });
}

export function isRubyNode(node: SentenceNode): node is SentenceRuby {
  return "reading" in node;
}

export const GATEN_SIX_FIELDS = [
  "Expression",
  "Reading",
  "Meaning",
  "Sentence",
  "Image",
  "SentenceFront",
] as const;

const GATEN_LEGACY_THREE = ["Expression", "Reading", "Meaning"] as const;
const GATEN_LEGACY_FOUR = ["Expression", "Reading", "Meaning", "Sentence"] as const;
const HAN_CODE_POINT = /\p{Script=Han}/u;
const LATIN_OR_DIGIT = /[\p{Script=Latin}\p{Number}]/u;
const COMBINING_MARK = /^\p{Mark}+$/u;

const NO_LINE_START = new Set([
  "。",
  "、",
  "，",
  "．",
  "！",
  "？",
  "：",
  "；",
  "・",
  "…",
  "‥",
  "」",
  "』",
  "）",
  "】",
  "〕",
  "〉",
  "》",
  "｝",
  "］",
  ")",
  "]",
  "}",
  "”",
  "’",
  "»",
  "›",
  ".",
  ",",
  "!",
  "?",
  ":",
  ";",
  "%",
  "％",
  "ー",
  "ｰ",
  "〜",
  "～",
  "—",
  "–",
  "―",
  "々",
  "ゝ",
  "ゞ",
  "ヽ",
  "ヾ",
  "〻",
  "ぁ",
  "ぃ",
  "ぅ",
  "ぇ",
  "ぉ",
  "っ",
  "ゃ",
  "ゅ",
  "ょ",
  "ゎ",
  "ゕ",
  "ゖ",
  "ァ",
  "ィ",
  "ゥ",
  "ェ",
  "ォ",
  "ッ",
  "ャ",
  "ュ",
  "ョ",
  "ヮ",
  "ヵ",
  "ヶ",
  "ｧ",
  "ｨ",
  "ｩ",
  "ｪ",
  "ｫ",
  "ｯ",
  "ｬ",
  "ｭ",
  "ｮ",
  "゛",
  "゜",
  "ﾞ",
  "ﾟ",
  "\u3099",
  "\u309A",
]);

const NO_LINE_END = new Set([
  "「",
  "『",
  "（",
  "【",
  "〔",
  "〈",
  "《",
  "｛",
  "［",
  "(",
  "[",
  "{",
  "“",
  "‘",
  "«",
  "‹",
  "￥",
  "¥",
]);

export function sameFieldNames(
  actual: readonly string[],
  expected: readonly string[]
): boolean {
  return actual.length === expected.length && actual.every((name, index) => name === expected[index]);
}

export function isGatenSixFieldSchema(fieldNames: readonly string[]): boolean {
  return sameFieldNames(fieldNames, GATEN_SIX_FIELDS);
}

export function isGatenLegacySchema(fieldNames: readonly string[]): boolean {
  return (
    sameFieldNames(fieldNames, GATEN_LEGACY_THREE) ||
    sameFieldNames(fieldNames, GATEN_LEGACY_FOUR)
  );
}

export function hasUnsupportedFieldMarkup(value: string, allowGatenMeaning = false): boolean {
  const markup = allowGatenMeaning
    ? value.replace(/<\/?(?:br|small)\s*\/?>/gi, "")
    : value;
  return /<[^>]*>|\[(?:sound|anki:play):|\{\{c\d+::/i.test(markup);
}

export function decodeHtmlEntities(value: string): string {
  return value.replace(
    /&(?:nbsp|amp|lt|gt|quot|#39|apos|#x[\da-f]+|#\d+);/gi,
    (entity) => {
      const lower = entity.toLowerCase();
      switch (lower) {
        case "&nbsp;":
          return " ";
        case "&amp;":
          return "&";
        case "&lt;":
          return "<";
        case "&gt;":
          return ">";
        case "&quot;":
          return '"';
        case "&#39;":
        case "&apos;":
          return "'";
        default: {
          const code = lower.startsWith("&#x")
            ? Number.parseInt(lower.slice(3, -1), 16)
            : Number.parseInt(lower.slice(2, -1), 10);
          if (Number.isFinite(code) && code > 0 && code <= 0x10ffff) {
            try {
              return String.fromCodePoint(code);
            } catch {
              return entity;
            }
          }
          return entity;
        }
      }
    }
  );
}

export function parseSentenceSegments(raw: string): SentenceSegment[] | null {
  const cleaned = raw
    .replace(/\[(?:sound|anki:play):[^\]]*\]/gi, "")
    .replace(/GRAYLINE_MARKER/g, " ");

  if (/\[(?:sound|anki:play):|\{\{c\d+::/i.test(cleaned)) return null;

  const withoutAllowed = cleaned.replace(/<\/?b\s*>|<br\s*\/?\s*>/gi, "");
  if (/<[^>]*>/.test(withoutAllowed)) return null;

  const segments: SentenceSegment[] = [];
  const tagPattern = /<(\/)?b\s*>|<br\s*\/?\s*>/gi;
  let lastIndex = 0;
  let boldDepth = 0;

  const pushText = (text: string, target: boolean) => {
    if (text.length === 0) return;
    const previous = segments[segments.length - 1];
    if (previous != null && previous.target === target) {
      previous.text += text;
    } else {
      segments.push({text, target});
    }
  };

  for (const match of cleaned.matchAll(tagPattern)) {
    const index = match.index ?? 0;
    if (index > lastIndex) {
      pushText(decodeHtmlEntities(cleaned.slice(lastIndex, index)), boldDepth > 0);
    }
    const token = match[0].toLowerCase();
    if (token.startsWith("<br")) {
      pushText("\n", boldDepth > 0);
    } else if (match[1] === "/") {
      if (boldDepth === 0) return null;
      boldDepth -= 1;
    } else {
      boldDepth += 1;
    }
    lastIndex = index + match[0].length;
  }

  if (boldDepth !== 0) return null;
  if (lastIndex < cleaned.length) {
    pushText(decodeHtmlEntities(cleaned.slice(lastIndex)), false);
  }

  while (segments.length > 0) {
    const first = segments[0];
    first.text = first.text.replace(/^\s+/, "");
    if (first.text.length > 0) break;
    segments.shift();
  }
  while (segments.length > 0) {
    const last = segments[segments.length - 1];
    last.text = last.text.replace(/\s+$/, "");
    if (last.text.length > 0) break;
    segments.pop();
  }

  return segments.length > 0 ? segments : null;
}

export function parseImageFilename(
  raw: string
): {ok: true; filename: string | null} | {ok: false} {
  const trimmed = raw.trim();
  if (trimmed === "") return {ok: true, filename: null};

  const match =
    /^<img(?:\s+[^>]*?)?\s+src\s*=\s*(?:"([^"]+)"|'([^']+)')(?:\s+[^>]*)?\s*\/?>$/i.exec(
      trimmed
    );
  if (match == null) return {ok: false};

  const filename = decodeHtmlEntities((match[1] ?? match[2] ?? "").trim());
  if (
    filename === "" ||
    filename === "." ||
    filename === ".." ||
    filename.includes("/") ||
    filename.includes("\\") ||
    filename.includes("<") ||
    filename.includes(">") ||
    /^[a-z][a-z0-9+.-]*:/i.test(filename)
  ) {
    return {ok: false};
  }
  return {ok: true, filename};
}

export function sentenceCardFor(
  card: Pick<AnkiCardResult, "fieldNames" | "fields">,
  preferences: Pick<AnkiPreferencesResult, "modelId"> | null
): SentenceCard | null {
  if (preferences?.modelId != null) return null;
  if (card.fieldNames.length !== card.fields.length) return null;
  if (!isGatenSixFieldSchema(card.fieldNames)) return null;

  const [expression, reading, meaning, sentence, image, sentenceFront] = card.fields;
  if (sentenceFront.trim() === "" || sentence.trim() === "" || expression.trim() === "") {
    return null;
  }

  if (
    hasUnsupportedFieldMarkup(expression) ||
    hasUnsupportedFieldMarkup(reading) ||
    hasUnsupportedFieldMarkup(meaning, true)
  ) {
    return null;
  }

  const segments = parseSentenceSegments(sentence);
  if (segments == null) return null;

  const parsedImage = parseImageFilename(image);
  if (!parsedImage.ok) return null;

  return {
    segments,
    image: parsedImage.filename,
    expression,
    reading,
    meaning,
  };
}

export function kanjiSourceFor(
  card: Pick<AnkiCardResult, "fieldNames" | "fields">,
  preferences: Pick<AnkiPreferencesResult, "modelId"> | null,
  answerFields: {expression: string} | null
): string {
  if (answerFields != null) return answerFields.expression;
  if (
    preferences?.modelId == null &&
    card.fieldNames.length === card.fields.length &&
    (isGatenSixFieldSchema(card.fieldNames) || isGatenLegacySchema(card.fieldNames))
  ) {
    const expression = card.fields[0] ?? "";
    return expression
      .replace(/\[(?:sound|anki:play):[^\]]*\]/gi, "")
      .replace(/<[^>]*>/g, "");
  }
  return card.fields.join("\n");
}

export function sentenceTypographyHtml(segments: readonly SentenceSegment[]): string {
  const body = segments
    .map((segment) =>
      segment.text
        .replace(/&/g, "&amp;")
        .replace(/</g, "&lt;")
        .replace(/>/g, "&gt;")
        .replace(/\n/g, "<br>")
    )
    .join("");
  return `<div class="sentence">${body}</div>`;
}

function appendSentencePiece(unit: SentenceUnit, piece: SentencePiece): void {
  const previous = unit[unit.length - 1];
  if (
    previous != null &&
    !previous.kanji &&
    !piece.kanji &&
    previous.target === piece.target &&
    COMBINING_MARK.test(piece.text)
  ) {
    previous.text += piece.text;
    return;
  }
  unit.push({text: piece.text, target: piece.target, kanji: piece.kanji});
}

function isHorizontalSpace(ch: string): boolean {
  return ch === " " || ch === "\t" || ch === "\u3000";
}

export function layoutSentenceLines(segments: readonly SentenceSegment[]): SentenceLine[] {
  const rawLines: SentencePiece[][] = [[]];

  for (const segment of segments) {
    const normalized = segment.text.replace(/\r\n?/g, "\n");
    let latinRun = "";
    const flushLatin = () => {
      if (latinRun.length === 0) return;
      rawLines[rawLines.length - 1].push({
        text: latinRun,
        target: segment.target,
        kanji: false,
      });
      latinRun = "";
    };

    for (const ch of normalized) {
      if (ch === "\n") {
        flushLatin();
        rawLines.push([]);
      } else if (LATIN_OR_DIGIT.test(ch)) {
        latinRun += ch;
      } else {
        flushLatin();
        rawLines[rawLines.length - 1].push({
          text: ch,
          target: segment.target,
          kanji: HAN_CODE_POINT.test(ch),
        });
      }
    }
    flushLatin();
  }

  return rawLines.map((atoms) => {
    const units: SentenceUnit[] = [];
    let pending: SentencePiece[] = [];

    for (const atom of atoms) {
      const singleChar = atom.text.length === 1;
      const isNoStart =
        singleChar && (NO_LINE_START.has(atom.text) || (!atom.kanji && isHorizontalSpace(atom.text)));
      const isNoEnd = !atom.kanji && singleChar && NO_LINE_END.has(atom.text);

      if (isNoStart) {
        if (pending.length > 0) {
          const unit: SentenceUnit = [];
          for (const piece of pending) appendSentencePiece(unit, piece);
          appendSentencePiece(unit, atom);
          units.push(unit);
          pending = [];
        } else if (units.length > 0) {
          appendSentencePiece(units[units.length - 1], atom);
        } else {
          units.push([{...atom}]);
        }
      } else if (isNoEnd) {
        pending.push(atom);
      } else {
        const unit: SentenceUnit = [];
        for (const piece of pending) appendSentencePiece(unit, piece);
        appendSentencePiece(unit, atom);
        units.push(unit);
        pending = [];
      }
    }

    if (pending.length > 0) {
      const unit: SentenceUnit = [];
      for (const piece of pending) appendSentencePiece(unit, piece);
      units.push(unit);
    }

    return units;
  });
}

function foldKatakanaToHiragana(value: string): string {
  let out = "";
  for (let i = 0; i < value.length; i++) {
    const code = value.charCodeAt(i);
    if (code >= 0x30a1 && code <= 0x30f6) {
      out += String.fromCharCode(code - 0x60);
    } else {
      out += value[i];
    }
  }
  return out;
}

function isKanjiOrIter(ch: string): boolean {
  return HAN_CODE_POINT.test(ch) || ch === "々" || ch === "〆";
}

function hasKanjiOrIter(text: string): boolean {
  for (const ch of text) {
    if (isKanjiOrIter(ch)) return true;
  }
  return false;
}

function splitMixedFuriganaStem(
  stem: string,
  reading: string,
  baseOffset: number
): FuriganaSpan[] {
  const blocks: Array<{start: number; end: number; kanji: boolean}> = [];
  let i = 0;
  while (i < stem.length) {
    const kanji = isKanjiOrIter(stem[i]);
    let j = i + 1;
    while (j < stem.length && isKanjiOrIter(stem[j]) === kanji) j++;
    blocks.push({start: i, end: j, kanji});
    i = j;
  }
  if (blocks.length === 1) {
    return [{start: baseOffset, end: baseOffset + stem.length, reading}];
  }

  const matchBlocks = (
    blockIndex: number,
    readingIndex: number,
    acc: FuriganaSpan[]
  ): FuriganaSpan[] | null => {
    if (blockIndex === blocks.length) {
      return readingIndex === reading.length ? acc.slice() : null;
    }
    const block = blocks[blockIndex];
    if (!block.kanji) {
      const literal = foldKatakanaToHiragana(stem.slice(block.start, block.end));
      if (!reading.startsWith(literal, readingIndex)) return null;
      return matchBlocks(blockIndex + 1, readingIndex + literal.length, acc);
    }
    if (blockIndex === blocks.length - 1) {
      if (readingIndex >= reading.length) return null;
      acc.push({
        start: baseOffset + block.start,
        end: baseOffset + block.end,
        reading: reading.slice(readingIndex),
      });
      const done = acc.slice();
      acc.pop();
      return done;
    }
    const next = blocks[blockIndex + 1];
    const nextLiteral = foldKatakanaToHiragana(stem.slice(next.start, next.end));
    let searchFrom = readingIndex + 1;
    while (searchFrom < reading.length) {
      const hit = reading.indexOf(nextLiteral, searchFrom);
      if (hit < 0) break;
      acc.push({
        start: baseOffset + block.start,
        end: baseOffset + block.end,
        reading: reading.slice(readingIndex, hit),
      });
      const found = matchBlocks(blockIndex + 1, hit, acc);
      if (found != null) return found;
      acc.pop();
      searchFrom = hit + 1;
    }
    return null;
  };

  return (
    matchBlocks(0, 0, []) ?? [{start: baseOffset, end: baseOffset + stem.length, reading}]
  );
}

export function alignWordFurigana(
  surface: string,
  baseForm: string,
  rawReading: string,
  offset: number
): FuriganaSpan[] {
  const reading = foldKatakanaToHiragana(rawReading.trim());
  if (reading.length === 0 || !hasKanjiOrIter(surface)) return [];

  if (baseForm === "来る" && reading === "くる" && surface.startsWith("来")) {
    const stemReading =
      surface === "来る"
        ? "く"
        : surface.startsWith("来な") ||
            surface.startsWith("来ら") ||
            surface.startsWith("来さ") ||
            surface.startsWith("来い") ||
            surface.startsWith("来よ")
          ? "こ"
          : "き";
    return [{start: offset, end: offset + 1, reading: stemReading}];
  }

  const base = hasKanjiOrIter(baseForm) ? baseForm : surface;
  const baseFolded = foldKatakanaToHiragana(base);

  let bStart = 0;
  let bEnd = base.length;
  let rStart = 0;
  let rEnd = reading.length;

  while (
    bEnd > bStart &&
    rEnd > rStart &&
    !isKanjiOrIter(base[bEnd - 1]) &&
    baseFolded[bEnd - 1] === reading[rEnd - 1]
  ) {
    bEnd -= 1;
    rEnd -= 1;
  }
  while (
    bStart < bEnd &&
    rStart < rEnd &&
    !isKanjiOrIter(base[bStart]) &&
    baseFolded[bStart] === reading[rStart]
  ) {
    bStart += 1;
    rStart += 1;
  }

  if (bStart >= bEnd || rStart >= rEnd) return [];
  if (surface.length < bEnd) return [];
  if (foldKatakanaToHiragana(surface.slice(0, bEnd)) !== baseFolded.slice(0, bEnd)) {
    return [];
  }

  const baseStem = base.slice(bStart, bEnd);
  const readingStem = reading.slice(rStart, rEnd);
  if (!hasKanjiOrIter(baseStem) || readingStem.length === 0) return [];

  return splitMixedFuriganaStem(baseStem, readingStem, offset + bStart);
}

export function mergeSentenceFurigana(
  segments: readonly SentenceSegment[],
  expression: string,
  reading: string,
  dictSpans: readonly FuriganaSpan[]
): FuriganaSpan[] {
  const plain = segments.map((s) => s.text).join("");
  const targetSpans: FuriganaSpan[] = [];
  let offset = 0;
  for (const segment of segments) {
    if (segment.target && reading.trim().length > 0) {
      const aligned = alignWordFurigana(segment.text, expression.trim(), reading, offset);
      for (const span of aligned) targetSpans.push(span);
    }
    offset += segment.text.length;
  }

  const overlaps = (a: FuriganaSpan, b: FuriganaSpan) => a.start < b.end && b.start < a.end;
  const validDict = dictSpans.filter((span) => {
    if (
      span.start < 0 ||
      span.end > plain.length ||
      span.start >= span.end ||
      span.reading.trim().length === 0
    ) {
      return false;
    }
    if (plain.slice(span.start, span.end).includes("\n")) return false;
    return !targetSpans.some((target) => overlaps(target, span));
  });

  const combined = [...targetSpans, ...validDict].sort((a, b) => a.start - b.start || a.end - b.end);
  const result: FuriganaSpan[] = [];
  let cursor = 0;
  for (const span of combined) {
    if (span.start < cursor) continue;
    result.push({start: span.start, end: span.end, reading: span.reading.trim()});
    cursor = span.end;
  }
  return result;
}

function appendSentenceNode(unit: SentenceFuriganaUnit, node: SentenceNode): void {
  if (!isRubyNode(node)) {
    const previous = unit[unit.length - 1];
    if (
      previous != null &&
      !isRubyNode(previous) &&
      !previous.kanji &&
      !node.kanji &&
      previous.target === node.target &&
      COMBINING_MARK.test(node.text)
    ) {
      previous.text += node.text;
      return;
    }
  }
  unit.push(node);
}

export function layoutSentenceLinesWithFurigana(
  segments: readonly SentenceSegment[],
  furigana: readonly FuriganaSpan[]
): SentenceFuriganaLine[] {
  if (furigana.length === 0) {
    return layoutSentenceLines(segments);
  }

  const chars: Array<{ch: string; target: boolean; offset: number}> = [];
  let offset = 0;
  for (const segment of segments) {
    const normalized = segment.text.replace(/\r\n?/g, "\n");
    for (let i = 0; i < normalized.length; ) {
      const cp = normalized.codePointAt(i)!;
      const ch = String.fromCodePoint(cp);
      chars.push({ch, target: segment.target, offset});
      i += ch.length;
      offset += ch.length;
    }
  }

  const rawLines: SentenceNode[][] = [[]];
  let spanIndex = 0;
  let idx = 0;

  while (idx < chars.length) {
    const current = chars[idx];
    while (spanIndex < furigana.length && furigana[spanIndex].end <= current.offset) {
      spanIndex += 1;
    }
    const span = spanIndex < furigana.length ? furigana[spanIndex] : null;
    if (span != null && span.start === current.offset) {
      const pieces: SentencePiece[] = [];
      let valid = true;
      let scan = idx;
      while (scan < chars.length && chars[scan].offset < span.end) {
        if (chars[scan].ch === "\n") {
          valid = false;
          break;
        }
        pieces.push({
          text: chars[scan].ch,
          target: chars[scan].target,
          kanji: HAN_CODE_POINT.test(chars[scan].ch),
        });
        scan += 1;
      }
      if (valid && pieces.length > 0 && (scan === chars.length || chars[scan].offset >= span.end)) {
        rawLines[rawLines.length - 1].push({reading: span.reading, pieces});
        idx = scan;
        spanIndex += 1;
        continue;
      }
    }

    if (current.ch === "\n") {
      rawLines.push([]);
      idx += 1;
      continue;
    }

    if (LATIN_OR_DIGIT.test(current.ch)) {
      let run = current.ch;
      const target = current.target;
      idx += 1;
      while (idx < chars.length) {
        const next = chars[idx];
        const nextSpan = spanIndex < furigana.length ? furigana[spanIndex] : null;
        if (
          next.target !== target ||
          !LATIN_OR_DIGIT.test(next.ch) ||
          (nextSpan != null && nextSpan.start === next.offset)
        ) {
          break;
        }
        run += next.ch;
        idx += 1;
      }
      rawLines[rawLines.length - 1].push({text: run, target, kanji: false});
      continue;
    }

    rawLines[rawLines.length - 1].push({
      text: current.ch,
      target: current.target,
      kanji: HAN_CODE_POINT.test(current.ch),
    });
    idx += 1;
  }

  return rawLines.map((atoms) => {
    const units: SentenceFuriganaUnit[] = [];
    let pending: SentenceNode[] = [];

    for (const atom of atoms) {
      const isNoStart =
        !isRubyNode(atom) &&
        atom.text.length === 1 &&
        (NO_LINE_START.has(atom.text) || (!atom.kanji && isHorizontalSpace(atom.text)));
      const isNoEnd =
        !isRubyNode(atom) && !atom.kanji && atom.text.length === 1 && NO_LINE_END.has(atom.text);

      if (isNoStart) {
        if (pending.length > 0) {
          const unit: SentenceFuriganaUnit = [];
          for (const node of pending) appendSentenceNode(unit, node);
          appendSentenceNode(unit, atom);
          units.push(unit);
          pending = [];
        } else if (units.length > 0) {
          appendSentenceNode(units[units.length - 1], atom);
        } else {
          units.push([atom]);
        }
      } else if (isNoEnd) {
        pending.push(atom);
      } else {
        const unit: SentenceFuriganaUnit = [];
        for (const node of pending) appendSentenceNode(unit, node);
        appendSentenceNode(unit, atom);
        units.push(unit);
        pending = [];
      }
    }

    if (pending.length > 0) {
      const unit: SentenceFuriganaUnit = [];
      for (const node of pending) appendSentenceNode(unit, node);
      units.push(unit);
    }

    return units;
  });
}
