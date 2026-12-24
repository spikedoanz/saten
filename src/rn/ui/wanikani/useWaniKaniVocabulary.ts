/**
 * Gaten
 * Copyright (C) 2026 Anurag Raut
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

/**
 * The WaniKani vocabulary behind a word, shared by the word detail page, the lookup sheet and the
 * Anki answer. Vocabulary rows exist only while WaniKani is the chosen kanji reference and a token is
 * stored; RTK has no vocabulary, and no stored token means there is nothing to ask. A failed,
 * restricted or missing lookup answers null so every surface simply omits the row.
 */
import { useEffect, useState } from "react";
import * as GatenWaniKani from "../../native/GatenWaniKani";
import type { VocabularySubject } from "../../native/GatenWaniKani";
import { useKanjiReferenceSource } from "../kanjiReference";

interface VocabularyAnswer {
  word: string;
  subject: VocabularySubject | null;
}

export function useWaniKaniVocabulary(
  word: string | null,
  reloadKey = 0,
): VocabularySubject | null {
  const source = useKanjiReferenceSource();
  const [answer, setAnswer] = useState<VocabularyAnswer>({ word: "", subject: null });
  const requestedWord = word != null && word.trim() !== "" ? word.trim() : null;

  useEffect(() => {
    if (source !== "wanikani" || requestedWord == null) {
      setAnswer({ word: "", subject: null });
      return;
    }
    let cancelled = false;
    setAnswer({ word: requestedWord, subject: null });
    (async () => {
      try {
        const configured = await GatenWaniKani.isConfigured();
        if (!configured) return;
        const result = await GatenWaniKani.lookupVocabulary(requestedWord, false);
        if (
          !cancelled &&
          result.status === "available" &&
          result.subject.kind === "vocabulary"
        ) {
          setAnswer({ word: requestedWord, subject: result.subject });
        }
      } catch {
        // A failure is an absent row, never a broken page: the rest of the screen still renders.
      }
    })();
    return () => {
      cancelled = true;
    };
  }, [requestedWord, source, reloadKey]);

  return answer.word === requestedWord ? answer.subject : null;
}
