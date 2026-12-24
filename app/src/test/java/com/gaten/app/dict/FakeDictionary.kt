/*
 * Gaten
 * Copyright (C) 2026 Anurag Raut
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.gaten.app.dict

/** Stand-in entry for the fake dictionaries used by the pure JVM tests. */
internal fun dictEntry(
    term: String,
    id: Int = 1,
    pos: List<String> = emptyList()
): DictEntry = DictEntry(
    id = id,
    primary = term,
    kanji = listOf(term),
    kana = listOf(term),
    glosses = listOf("gloss of $term"),
    pos = pos,
    common = false
)

/** A lookup lambda that only knows [terms]; every other term yields no entries. */
internal fun dictionaryOf(vararg terms: String): (String) -> List<DictEntry> {
    val byTerm = terms
        .mapIndexed { index, term -> term to listOf(dictEntry(term, index + 1)) }
        .toMap()
    return { term -> byTerm[term] ?: emptyList() }
}

/** A lookup lambda that associates each term with explicit POS tags for word-type testing. */
internal fun typedDictionaryOf(vararg entries: Pair<String, List<String>>): (String) -> List<DictEntry> {
    val byTerm = entries.groupBy({ it.first }) { (term, pos) -> dictEntry(term, pos = pos) }
    return { term -> byTerm[term] ?: emptyList() }
}
