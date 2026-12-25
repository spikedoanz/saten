/*
 * Gaten
 * Copyright (C) 2026 Anurag Raut
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.gaten.app.dict

/**
 * Verb/adjective conjugation classes used to constrain deinflection candidates against JMdict POS
 * tags. Prevents e.g. an ichidan continuative-stem rule from matching a noun or a godan verb.
 */
enum class WordType {
    ICHIDAN,
    GODAN_U,
    GODAN_KU,
    GODAN_GU,
    GODAN_SU,
    GODAN_TSU,
    GODAN_NU,
    GODAN_BU,
    GODAN_MU,
    GODAN_RU,
    SURU,
    KURU,
    I_ADJ
}

/** One deinflection candidate [base] and the [wordTypes] it is valid for (empty = unrestricted). */
data class Deinflection(
    val base: String,
    val wordTypes: Set<WordType> = emptySet()
)

/**
 * Suffix-based deinflection for Japanese dictionary lookup.
 *
 * The rule set is intentionally generous: a rule may produce a candidate that is not a real word,
 * but [WordScanner] re-looks-up every candidate in JMdict and keeps only the entries whose word
 * class matches [Deinflection.wordTypes]. A wrong candidate is therefore filtered out, while a
 * missing rule would silently lose a word.
 */
object Deinflector {
    /** How many rules may be chained (食べさせられた = 3 steps). */
    private const val MAX_DEPTH = 3

    /**
     * Suffix rewriting rule.
     *
     * [priority] breaks ties between rules sharing the same [from] suffix, e.g. した -> する for
     * する-verbs against した -> す for a 話す-like godan verb: lower wins.
     *
     * [wholeWord] marks rules whose suffix already is the complete inflected word (する / 来る /
     * 行く readings such as します or きた), as opposed to rules that keep a stem in front of the
     * suffix (します inside 書きます). Which kind is preferred depends on the surface: した alone is
     * する, 話した is 話す.
     *
     * [continuativeStem] marks bare 連用形 (masu-stem) rules (食べ -> 食べる, 書き -> 書く, し -> する,
     * き/来 -> 来る). They only fire on the initial surface (never chained further) and carry the
     * lowest priority so exact matches and longer conventional inflections always win first.
     */
    private data class Rule(
        val from: String,
        val to: String,
        val priority: Int,
        val wholeWord: Boolean = false,
        val wordTypes: Set<WordType> = emptySet(),
        val continuativeStem: Boolean = false
    )

    private const val PRIORITY_IRREGULAR = 0
    private const val PRIORITY_GODAN = 1
    private const val PRIORITY_ICHIDAN = 2
    private const val PRIORITY_ADJECTIVE = 3
    private const val PRIORITY_REDUCTION = 4
    private const val PRIORITY_IMPERATIVE = 5
    private const val PRIORITY_CONTINUATIVE = 6

    private data class GodanGroup(
        val ending: String,
        val stems: List<String>,
        val wordType: WordType
    )

    /**
     * Godan endings with their four stems: a (ない/れる/せる), i (ます/たい), e (ば/可能/命令),
     * o (意向), paired with the [WordType] required in JMdict.
     */
    private val GODAN_STEMS = listOf(
        GodanGroup("う", listOf("わ", "い", "え", "お"), WordType.GODAN_U),
        GodanGroup("く", listOf("か", "き", "け", "こ"), WordType.GODAN_KU),
        GodanGroup("ぐ", listOf("が", "ぎ", "げ", "ご"), WordType.GODAN_GU),
        GodanGroup("す", listOf("さ", "し", "せ", "そ"), WordType.GODAN_SU),
        GodanGroup("つ", listOf("た", "ち", "て", "と"), WordType.GODAN_TSU),
        GodanGroup("ぬ", listOf("な", "に", "ね", "の"), WordType.GODAN_NU),
        GodanGroup("ぶ", listOf("ば", "び", "べ", "ぼ"), WordType.GODAN_BU),
        GodanGroup("む", listOf("ま", "み", "め", "も"), WordType.GODAN_MU),
        GodanGroup("る", listOf("ら", "り", "れ", "ろ"), WordType.GODAN_RU)
    )

    /** て-form and past-tense endings for every godan ending. */
    private val GODAN_TE_TA = mapOf(
        "う" to ("って" to "った"),
        "く" to ("いて" to "いた"),
        "ぐ" to ("いで" to "いだ"),
        "す" to ("して" to "した"),
        "つ" to ("って" to "った"),
        "ぬ" to ("んで" to "んだ"),
        "ぶ" to ("んで" to "んだ"),
        "む" to ("んで" to "んだ"),
        "る" to ("って" to "った")
    )

    /** Auxiliaries attached to the i-stem (連用形): 買います, 買いたい, 買いそう. */
    private val I_STEM_AUX = listOf(
        "ます", "ません", "ました", "ませんでした", "ませんか", "ましょう",
        "たい", "たかった", "たくない", "たくなかった", "たがる",
        "ながら", "なさい", "そう", "すぎる"
    )

    /** Auxiliaries attached to the a-stem (未然形): 買わない, 買われる, 買わせる, 買わず. */
    private val A_STEM_AUX = listOf(
        "ない", "なかった", "なくて", "ないで", "ないでください",
        "ず", "ずに", "ぬ",
        "れる", "れた", "れない", "れなかった",
        "せる", "せた", "せない", "せられる",
        "される", "された", "させられる",
        "なきゃ", "なけりゃ"
    )

    /** Ichidan (る-verb) endings: the auxiliary replaces る. */
    private val ICHIDAN_SUFFIXES = listOf(
        "ます", "ません", "ました", "ませんでした", "ませんか", "ましょう",
        "たい", "たかった", "たくない", "たくなかった", "たがる",
        "ながら", "なさい", "そう", "すぎる",
        "て", "た", "ない", "なかった", "なくて", "ないで", "ないでください",
        "ず", "ずに", "ぬ", "れば", "ろ", "よう",
        "られる", "られない", "られた", "られなかった",
        "れる", "れない", "れた",
        "させる", "させない", "させた", "させられる", "させられた",
        "ている", "ています", "ていた", "ていません",
        "てる", "てた", "てください",
        "てしまう", "てしまった", "てしまいます", "てしまいません",
        "ちゃった", "ちゃう", "ちゃ"
    )

    private val SURU_TYPES = setOf(WordType.SURU)
    private val KURU_TYPES = setOf(WordType.KURU)
    private val ICHIDAN_TYPES = setOf(WordType.ICHIDAN)
    private val GODAN_KU_TYPES = setOf(WordType.GODAN_KU)
    private val I_ADJ_TYPES = setOf(WordType.I_ADJ)

    /** する / 来る / 行く readings, whose suffix is the inflected word itself. */
    private val IRREGULAR_RULES = listOf(
        Rule("します", "する", PRIORITY_IRREGULAR, wholeWord = true, wordTypes = SURU_TYPES),
        Rule("しません", "する", PRIORITY_IRREGULAR, wholeWord = true, wordTypes = SURU_TYPES),
        Rule("しました", "する", PRIORITY_IRREGULAR, wholeWord = true, wordTypes = SURU_TYPES),
        Rule("しませんでした", "する", PRIORITY_IRREGULAR, wholeWord = true, wordTypes = SURU_TYPES),
        Rule("しましょう", "する", PRIORITY_IRREGULAR, wholeWord = true, wordTypes = SURU_TYPES),
        Rule("しない", "する", PRIORITY_IRREGULAR, wholeWord = true, wordTypes = SURU_TYPES),
        Rule("しなかった", "する", PRIORITY_IRREGULAR, wholeWord = true, wordTypes = SURU_TYPES),
        Rule("しなくて", "する", PRIORITY_IRREGULAR, wholeWord = true, wordTypes = SURU_TYPES),
        Rule("しないで", "する", PRIORITY_IRREGULAR, wholeWord = true, wordTypes = SURU_TYPES),
        Rule("せず", "する", PRIORITY_IRREGULAR, wholeWord = true, wordTypes = SURU_TYPES),
        Rule("せぬ", "する", PRIORITY_IRREGULAR, wholeWord = true, wordTypes = SURU_TYPES),
        Rule("すれば", "する", PRIORITY_IRREGULAR, wholeWord = true, wordTypes = SURU_TYPES),
        Rule("しろ", "する", PRIORITY_IRREGULAR, wholeWord = true, wordTypes = SURU_TYPES),
        Rule("しよう", "する", PRIORITY_IRREGULAR, wholeWord = true, wordTypes = SURU_TYPES),
        Rule("して", "する", PRIORITY_IRREGULAR, wholeWord = true, wordTypes = SURU_TYPES),
        Rule("した", "する", PRIORITY_IRREGULAR, wholeWord = true, wordTypes = SURU_TYPES),
        Rule("してる", "する", PRIORITY_IRREGULAR, wholeWord = true, wordTypes = SURU_TYPES),
        Rule("している", "する", PRIORITY_IRREGULAR, wholeWord = true, wordTypes = SURU_TYPES),
        Rule("しています", "する", PRIORITY_IRREGULAR, wholeWord = true, wordTypes = SURU_TYPES),
        Rule("しそう", "する", PRIORITY_IRREGULAR, wholeWord = true, wordTypes = SURU_TYPES),
        Rule("したい", "する", PRIORITY_IRREGULAR, wholeWord = true, wordTypes = SURU_TYPES),
        Rule("したくない", "する", PRIORITY_IRREGULAR, wholeWord = true, wordTypes = SURU_TYPES),
        Rule("される", "する", PRIORITY_IRREGULAR, wholeWord = true, wordTypes = SURU_TYPES),
        Rule("された", "する", PRIORITY_IRREGULAR, wholeWord = true, wordTypes = SURU_TYPES),
        Rule("させられる", "する", PRIORITY_IRREGULAR, wholeWord = true, wordTypes = SURU_TYPES),
        Rule("し", "する", PRIORITY_CONTINUATIVE, wholeWord = true, wordTypes = SURU_TYPES, continuativeStem = true),
        Rule("できます", "できる", PRIORITY_IRREGULAR, wholeWord = true, wordTypes = ICHIDAN_TYPES),
        Rule("できません", "できる", PRIORITY_IRREGULAR, wholeWord = true, wordTypes = ICHIDAN_TYPES),
        Rule("できた", "できる", PRIORITY_IRREGULAR, wholeWord = true, wordTypes = ICHIDAN_TYPES),
        // 来る read in kana.
        Rule("きます", "くる", PRIORITY_IRREGULAR, wholeWord = true, wordTypes = KURU_TYPES),
        Rule("きません", "くる", PRIORITY_IRREGULAR, wholeWord = true, wordTypes = KURU_TYPES),
        Rule("きました", "くる", PRIORITY_IRREGULAR, wholeWord = true, wordTypes = KURU_TYPES),
        Rule("きて", "くる", PRIORITY_IRREGULAR, wholeWord = true, wordTypes = KURU_TYPES),
        Rule("きた", "くる", PRIORITY_IRREGULAR, wholeWord = true, wordTypes = KURU_TYPES),
        Rule("こない", "くる", PRIORITY_IRREGULAR, wholeWord = true, wordTypes = KURU_TYPES),
        Rule("こなかった", "くる", PRIORITY_IRREGULAR, wholeWord = true, wordTypes = KURU_TYPES),
        Rule("こなくて", "くる", PRIORITY_IRREGULAR, wholeWord = true, wordTypes = KURU_TYPES),
        Rule("こられる", "くる", PRIORITY_IRREGULAR, wholeWord = true, wordTypes = KURU_TYPES),
        Rule("こられた", "くる", PRIORITY_IRREGULAR, wholeWord = true, wordTypes = KURU_TYPES),
        Rule("こさせる", "くる", PRIORITY_IRREGULAR, wholeWord = true, wordTypes = KURU_TYPES),
        Rule("こさせられる", "くる", PRIORITY_IRREGULAR, wholeWord = true, wordTypes = KURU_TYPES),
        Rule("くれば", "くる", PRIORITY_IRREGULAR, wholeWord = true, wordTypes = KURU_TYPES),
        Rule("こい", "くる", PRIORITY_IRREGULAR, wholeWord = true, wordTypes = KURU_TYPES),
        Rule("こよう", "くる", PRIORITY_IRREGULAR, wholeWord = true, wordTypes = KURU_TYPES),
        Rule("こず", "くる", PRIORITY_IRREGULAR, wholeWord = true, wordTypes = KURU_TYPES),
        Rule("き", "くる", PRIORITY_CONTINUATIVE, wholeWord = true, wordTypes = KURU_TYPES, continuativeStem = true),
        // 来る written with kanji.
        Rule("来ます", "来る", PRIORITY_IRREGULAR, wholeWord = true, wordTypes = KURU_TYPES),
        Rule("来ません", "来る", PRIORITY_IRREGULAR, wholeWord = true, wordTypes = KURU_TYPES),
        Rule("来ました", "来る", PRIORITY_IRREGULAR, wholeWord = true, wordTypes = KURU_TYPES),
        Rule("来ませんでした", "来る", PRIORITY_IRREGULAR, wholeWord = true, wordTypes = KURU_TYPES),
        Rule("来ましょう", "来る", PRIORITY_IRREGULAR, wholeWord = true, wordTypes = KURU_TYPES),
        Rule("来て", "来る", PRIORITY_IRREGULAR, wholeWord = true, wordTypes = KURU_TYPES),
        Rule("来た", "来る", PRIORITY_IRREGULAR, wholeWord = true, wordTypes = KURU_TYPES),
        Rule("来ない", "来る", PRIORITY_IRREGULAR, wholeWord = true, wordTypes = KURU_TYPES),
        Rule("来なかった", "来る", PRIORITY_IRREGULAR, wholeWord = true, wordTypes = KURU_TYPES),
        Rule("来なくて", "来る", PRIORITY_IRREGULAR, wholeWord = true, wordTypes = KURU_TYPES),
        Rule("来ないで", "来る", PRIORITY_IRREGULAR, wholeWord = true, wordTypes = KURU_TYPES),
        Rule("来られる", "来る", PRIORITY_IRREGULAR, wholeWord = true, wordTypes = KURU_TYPES),
        Rule("来られた", "来る", PRIORITY_IRREGULAR, wholeWord = true, wordTypes = KURU_TYPES),
        Rule("来させる", "来る", PRIORITY_IRREGULAR, wholeWord = true, wordTypes = KURU_TYPES),
        Rule("来させられる", "来る", PRIORITY_IRREGULAR, wholeWord = true, wordTypes = KURU_TYPES),
        Rule("来れば", "来る", PRIORITY_IRREGULAR, wholeWord = true, wordTypes = KURU_TYPES),
        Rule("来い", "来る", PRIORITY_IRREGULAR, wholeWord = true, wordTypes = KURU_TYPES),
        Rule("来よう", "来る", PRIORITY_IRREGULAR, wholeWord = true, wordTypes = KURU_TYPES),
        Rule("来ず", "来る", PRIORITY_IRREGULAR, wholeWord = true, wordTypes = KURU_TYPES),
        Rule("来", "来る", PRIORITY_CONTINUATIVE, wholeWord = true, wordTypes = KURU_TYPES, continuativeStem = true),
        // 行く is the one godan verb with irregular て/た forms (行って, 行った).
        Rule("行って", "行く", PRIORITY_IRREGULAR, wholeWord = true, wordTypes = GODAN_KU_TYPES),
        Rule("行った", "行く", PRIORITY_IRREGULAR, wholeWord = true, wordTypes = GODAN_KU_TYPES),
        Rule("行っちゃった", "行く", PRIORITY_IRREGULAR, wholeWord = true, wordTypes = GODAN_KU_TYPES),
        Rule("いって", "いく", PRIORITY_IRREGULAR, wholeWord = true, wordTypes = GODAN_KU_TYPES),
        Rule("いった", "いく", PRIORITY_IRREGULAR, wholeWord = true, wordTypes = GODAN_KU_TYPES),
        Rule("いっちゃった", "いく", PRIORITY_IRREGULAR, wholeWord = true, wordTypes = GODAN_KU_TYPES)
    )

    /** い-adjectives (高かった -> 高い) and copula endings on nouns and sentences. */
    private val ADJECTIVE_RULES = listOf(
        Rule("くなかった", "い", PRIORITY_ADJECTIVE, wordTypes = I_ADJ_TYPES),
        Rule("かった", "い", PRIORITY_ADJECTIVE, wordTypes = I_ADJ_TYPES),
        Rule("くなくて", "い", PRIORITY_ADJECTIVE, wordTypes = I_ADJ_TYPES),
        Rule("くない", "い", PRIORITY_ADJECTIVE, wordTypes = I_ADJ_TYPES),
        Rule("くて", "い", PRIORITY_ADJECTIVE, wordTypes = I_ADJ_TYPES),
        Rule("ければ", "い", PRIORITY_ADJECTIVE, wordTypes = I_ADJ_TYPES),
        Rule("かったら", "い", PRIORITY_ADJECTIVE, wordTypes = I_ADJ_TYPES),
        Rule("かったり", "い", PRIORITY_ADJECTIVE, wordTypes = I_ADJ_TYPES),
        Rule("そう", "い", PRIORITY_ADJECTIVE, wordTypes = I_ADJ_TYPES),
        Rule("すぎる", "い", PRIORITY_ADJECTIVE, wordTypes = I_ADJ_TYPES),
        Rule("く", "い", PRIORITY_ADJECTIVE, wordTypes = I_ADJ_TYPES),
        Rule("さ", "い", PRIORITY_ADJECTIVE, wordTypes = I_ADJ_TYPES),
        // いい has an irregular stem (よかった, よくない).
        Rule("よかった", "いい", PRIORITY_ADJECTIVE, wordTypes = I_ADJ_TYPES),
        Rule("よくない", "いい", PRIORITY_ADJECTIVE, wordTypes = I_ADJ_TYPES),
        Rule("よくて", "いい", PRIORITY_ADJECTIVE, wordTypes = I_ADJ_TYPES),
        Rule("よく", "いい", PRIORITY_ADJECTIVE, wordTypes = I_ADJ_TYPES),
        // Copula endings, stripped instead of rewritten.
        Rule("ではありません", "", PRIORITY_ADJECTIVE),
        Rule("ではない", "", PRIORITY_ADJECTIVE),
        Rule("じゃなかった", "", PRIORITY_ADJECTIVE),
        Rule("ではなかった", "", PRIORITY_ADJECTIVE),
        Rule("でしょう", "", PRIORITY_ADJECTIVE),
        Rule("だろう", "", PRIORITY_ADJECTIVE),
        Rule("じゃない", "", PRIORITY_ADJECTIVE),
        Rule("でした", "", PRIORITY_ADJECTIVE),
        Rule("だった", "", PRIORITY_ADJECTIVE),
        Rule("です", "", PRIORITY_ADJECTIVE)
    )

    /** Rewritings that make a longer inflection reachable in one step. */
    private val REDUCTION_RULES = listOf(
        Rule("なかった", "ない", PRIORITY_REDUCTION),
        Rule("なくて", "ない", PRIORITY_REDUCTION),
        Rule("ませんでした", "ません", PRIORITY_REDUCTION),
        Rule("ましょう", "ます", PRIORITY_REDUCTION),
        Rule("ています", "ている", PRIORITY_REDUCTION),
        Rule("いました", "います", PRIORITY_REDUCTION),
        Rule("いません", "います", PRIORITY_REDUCTION),
        Rule("たかった", "たい", PRIORITY_REDUCTION),
        Rule("たくなかった", "たくない", PRIORITY_REDUCTION)
    )

    /** The complete rule table; for equal keys the declaration order above decides. */
    private val RULES: List<Rule> = buildRules()

    /**
     * Rules indexed by the last character of [Rule.from] for O(1) candidate lookup instead of
     * scanning all ~550 suffix rules on every substring probe. Empty-suffix rules (bare ichidan
     * continuative stem) are kept separate and only checked at depth 0 when allowed.
     */
    private val RULES_BY_LAST_CHAR: Map<Char, List<Rule>> = RULES
        .filter { it.from.isNotEmpty() }
        .groupBy { it.from.last() }

    private val EMPTY_SUFFIX_RULES: List<Rule> = RULES.filter { it.from.isEmpty() }

    /** One rule applied to one form, with everything needed to rank it. */
    private data class Match(
        val base: String,
        val wordTypes: Set<WordType>,
        val suffixLength: Int,
        val bucket: Int,
        val priority: Int
    )

    /** A longer suffix is a more specific reading, then the reading kind, then the rule priority. */
    private val MATCH_ORDER = compareByDescending<Match> { it.suffixLength }
        .thenBy { it.bucket }
        .thenBy { it.priority }

    private fun buildRules(): List<Rule> {
        val rules = ArrayList<Rule>(256)

        for ((ending, stems, wordType) in GODAN_STEMS) {
            val aStem = stems[0]
            val iStem = stems[1]
            val eStem = stems[2]
            val oStem = stems[3]
            val types = setOf(wordType)

            for (aux in I_STEM_AUX) rules.add(Rule(iStem + aux, ending, PRIORITY_GODAN, wordTypes = types))
            rules.add(
                Rule(
                    iStem,
                    ending,
                    PRIORITY_CONTINUATIVE,
                    wordTypes = types,
                    continuativeStem = true
                )
            )
            for (aux in A_STEM_AUX) rules.add(Rule(aStem + aux, ending, PRIORITY_GODAN, wordTypes = types))
            rules.add(Rule(eStem + "ば", ending, PRIORITY_GODAN, wordTypes = types))
            rules.add(Rule(eStem + "る", ending, PRIORITY_GODAN, wordTypes = types))
            rules.add(Rule(oStem + "う", ending, PRIORITY_GODAN, wordTypes = types))
            // The bare e-stem (命令形) shares て with the ichidan て-form, which is far more common.
            rules.add(Rule(eStem, ending, PRIORITY_IMPERATIVE, wordTypes = types))

            val (te, ta) = GODAN_TE_TA.getValue(ending)
            rules.add(Rule(te, ending, PRIORITY_GODAN, wordTypes = types))
            rules.add(Rule(ta, ending, PRIORITY_GODAN, wordTypes = types))
            rules.add(Rule(ta + "ら", ending, PRIORITY_GODAN, wordTypes = types))
            rules.add(Rule(te + "いる", ending, PRIORITY_GODAN, wordTypes = types))
            rules.add(Rule(te + "います", ending, PRIORITY_GODAN, wordTypes = types))
            rules.add(Rule(te + "いた", ending, PRIORITY_GODAN, wordTypes = types))
            rules.add(Rule(te + "いません", ending, PRIORITY_GODAN, wordTypes = types))
            rules.add(Rule(te + "る", ending, PRIORITY_GODAN, wordTypes = types))
            rules.add(Rule(te + "た", ending, PRIORITY_GODAN, wordTypes = types))
            rules.add(Rule(te + "ください", ending, PRIORITY_GODAN, wordTypes = types))
            rules.add(Rule(te + "しまう", ending, PRIORITY_GODAN, wordTypes = types))
            rules.add(Rule(te + "しまった", ending, PRIORITY_GODAN, wordTypes = types))
            rules.add(Rule(te + "しまいます", ending, PRIORITY_GODAN, wordTypes = types))
            rules.add(Rule(te + "しまいません", ending, PRIORITY_GODAN, wordTypes = types))

            // Colloquial 〜てしまう -> 〜ちゃう / 〜でしまう -> 〜じゃう.
            val contraction = te.dropLast(1) + if (te.endsWith("で")) "じゃう" else "ちゃう"
            rules.add(Rule(contraction, ending, PRIORITY_GODAN, wordTypes = types))
            rules.add(Rule(contraction.dropLast(1) + "った", ending, PRIORITY_GODAN, wordTypes = types))
        }

        for (suffix in ICHIDAN_SUFFIXES) {
            rules.add(Rule(suffix, "る", PRIORITY_ICHIDAN, wordTypes = ICHIDAN_TYPES))
        }
        rules.add(
            Rule(
                "",
                "る",
                PRIORITY_CONTINUATIVE,
                wordTypes = ICHIDAN_TYPES,
                continuativeStem = true
            )
        )

        rules.addAll(IRREGULAR_RULES)
        rules.addAll(ADJECTIVE_RULES)
        rules.addAll(REDUCTION_RULES)

        return rules
    }

    /**
     * Typed base-form candidates for an inflected [surface], most likely first, deduplicated, never
     * containing [surface] itself. Rules are chained (up to [MAX_DEPTH] steps) breadth-first, so
     * single-step readings are offered before multi-step ones.
     *
     * Set [allowContinuativeStem] to false when scanning for heuristic repair coverage so bare
     * continuative stems do not cause characters to be rewritten into stem matches.
     */
    fun deinflect(surface: String, allowContinuativeStem: Boolean = true): List<Deinflection> {
        if (surface.isEmpty()) return emptyList()

        val found = ArrayList<Deinflection>(8)
        val seen = HashSet<Deinflection>(16)
        val matches = ArrayList<Match>(12)

        var frontier = listOf(Deinflection(surface))
        repeat(MAX_DEPTH) { depth ->
            val next = ArrayList<Deinflection>(8)
            for (node in frontier) {
                val form = node.base
                if (form.isEmpty()) continue
                matches.clear()
                val lastCharRules = RULES_BY_LAST_CHAR[form[form.length - 1]]
                if (lastCharRules != null) {
                    for (i in lastCharRules.indices) {
                        val rule = lastCharRules[i]
                        if (rule.continuativeStem && (!allowContinuativeStem || depth > 0)) continue
                        val from = rule.from
                        if (from.length > form.length || !form.endsWith(from)) continue
                        val base = form.dropLast(from.length) + rule.to
                        if (base.isEmpty() || base == form || base == surface) continue
                        val wordTypes = if (rule.wordTypes.isNotEmpty()) rule.wordTypes else node.wordTypes
                        val pureSuffix = from.length == form.length
                        matches.add(
                            Match(
                                base,
                                wordTypes,
                                from.length,
                                if (pureSuffix == rule.wholeWord) 0 else 1,
                                rule.priority
                            )
                        )
                    }
                }
                if (depth == 0 && allowContinuativeStem) {
                    for (i in EMPTY_SUFFIX_RULES.indices) {
                        val rule = EMPTY_SUFFIX_RULES[i]
                        val base = form + rule.to
                        if (base == form || base == surface) continue
                        val wordTypes = if (rule.wordTypes.isNotEmpty()) rule.wordTypes else node.wordTypes
                        matches.add(Match(base, wordTypes, 0, 1, rule.priority))
                    }
                }
                if (matches.size > 1) matches.sortWith(MATCH_ORDER)
                for (i in matches.indices) {
                    val match = matches[i]
                    val candidate = Deinflection(match.base, match.wordTypes)
                    if (seen.add(candidate)) next.add(candidate)
                }
            }
            if (next.isEmpty()) return found
            found.addAll(next)
            frontier = next
        }
        return found
    }

    /**
     * Base-form strings for an inflected [surface], most likely first, deduplicated.
     * Callers that have JMdict [DictEntry.pos] should use [deinflect] + [matchesWordTypes].
     */
    fun candidates(surface: String, allowContinuativeStem: Boolean = true): List<String> =
        deinflect(surface, allowContinuativeStem).map { it.base }.distinct()

    /**
     * True when [entry] matches at least one constraint in [wordTypes], when [wordTypes] is empty
     * (unrestricted rule such as copula stripping), or when [entry.pos] is empty (untyped test fixture).
     */
    fun matchesWordTypes(entry: DictEntry, wordTypes: Set<WordType>): Boolean {
        if (wordTypes.isEmpty() || entry.pos.isEmpty()) return true
        return entry.pos.any { tag -> wordTypes.any { type -> matchesPosTag(tag, type) } }
    }

    private fun matchesPosTag(tag: String, type: WordType): Boolean = when (type) {
        WordType.ICHIDAN -> tag == "v1" || tag.startsWith("v1-") || tag.startsWith("Ichidan verb")
        WordType.GODAN_U -> tag == "v5u" || tag == "v5u-s" || tag.startsWith("Godan verb with 'u' ending")
        WordType.GODAN_KU ->
            tag == "v5k" || tag == "v5k-s" ||
                tag == "Godan verb with 'ku' ending" ||
                tag == "Godan verb - Iku/Yuku special class"
        WordType.GODAN_GU -> tag == "v5g" || tag == "Godan verb with 'gu' ending"
        WordType.GODAN_SU -> tag == "v5s" || tag == "Godan verb with 'su' ending"
        WordType.GODAN_TSU -> tag == "v5t" || tag == "Godan verb with 'tsu' ending"
        WordType.GODAN_NU -> tag == "v5n" || tag == "Godan verb with 'nu' ending"
        WordType.GODAN_BU -> tag == "v5b" || tag == "Godan verb with 'bu' ending"
        WordType.GODAN_MU -> tag == "v5m" || tag == "Godan verb with 'mu' ending"
        WordType.GODAN_RU ->
            tag == "v5r" || tag == "v5r-i" || tag == "v5aru" || tag == "vr" ||
                tag.startsWith("Godan verb with 'ru' ending") ||
                tag == "Godan verb - -aru special class" ||
                tag == "irregular ru verb, plain form ends with -ri"
        WordType.SURU -> tag == "vs-i" || tag == "vs-s" || tag.startsWith("suru verb")
        WordType.KURU -> tag == "vk" || tag.startsWith("Kuru verb")
        WordType.I_ADJ -> tag == "adj-i" || tag == "adj-ix" || tag.startsWith("adjective (keiyoushi)") || tag == "auxiliary adjective"
    }
}
