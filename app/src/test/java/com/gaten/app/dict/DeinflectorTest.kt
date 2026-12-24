/*
 * Gaten
 * Copyright (C) 2026 Anurag Raut
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.gaten.app.dict

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DeinflectorTest {

    private fun candidates(surface: String) = Deinflector.candidates(surface)

    private fun assertCandidate(surface: String, expected: String) {
        val actual = candidates(surface)
        assertTrue(
            "candidates(\"$surface\") = $actual should contain \"$expected\"",
            actual.contains(expected)
        )
    }

    private fun assertFirstCandidate(surface: String, expected: String) {
        val actual = candidates(surface)
        assertEquals(
            "candidates(\"$surface\") = $actual should start with \"$expected\"",
            expected,
            actual.first()
        )
    }

    @Test
    fun ichidanForms() {
        assertFirstCandidate("食べた", "食べる")
        assertFirstCandidate("食べて", "食べる")
        assertFirstCandidate("食べます", "食べる")
        assertFirstCandidate("食べました", "食べる")
        assertCandidate("食べません", "食べる")
        assertFirstCandidate("食べない", "食べる")
        assertFirstCandidate("食べなかった", "食べる")
        assertCandidate("食べている", "食べる")
        assertCandidate("食べちゃった", "食べる")
        assertCandidate("食べれば", "食べる")
        assertCandidate("食べよう", "食べる")
        assertCandidate("食べろ", "食べる")
    }

    @Test
    fun godanTeAndPastForms() {
        assertFirstCandidate("買った", "買う")
        assertFirstCandidate("書いて", "書く")
        assertFirstCandidate("泳いだ", "泳ぐ")
        assertCandidate("話して", "話す")
        assertCandidate("待って", "待つ")
        assertCandidate("死んだ", "死ぬ")
        assertCandidate("遊んだ", "遊ぶ")
        assertCandidate("読んだ", "読む")
    }

    @Test
    fun godanStemForms() {
        assertFirstCandidate("書きます", "書く")
        assertFirstCandidate("飲まない", "飲む")
        assertCandidate("飲まなかった", "飲む")
        assertCandidate("話します", "話す")
        assertCandidate("帰ります", "帰る")
        assertCandidate("遊びたい", "遊ぶ")
        assertCandidate("書けば", "書く")
        assertCandidate("読める", "読む")
        assertCandidate("行かない", "行く")
        assertCandidate("買いました", "買う")
    }

    @Test
    fun godanRuVerbs() {
        assertFirstCandidate("あります", "ある")
        assertFirstCandidate("帰ります", "帰る")
        assertCandidate("分かりません", "分かる")
        assertCandidate("帰らない", "帰る")
        assertCandidate("帰って", "帰る")
        assertCandidate("分かった", "分かる")
        assertCandidate("帰れる", "帰る")
        assertCandidate("帰ろう", "帰る")
    }

    @Test
    fun irregularTeFormsOfIku() {
        assertFirstCandidate("いった", "いく")
        assertFirstCandidate("いって", "いく")
        assertCandidate("いっちゃった", "いく")
    }

    @Test
    fun passivePotentialAndCausative() {
        assertCandidate("食べられる", "食べる")
        assertCandidate("食べられなかった", "食べる")
        assertCandidate("買われる", "買う")
        assertCandidate("買われた", "買う")
        assertCandidate("食べさせる", "食べる")
        assertCandidate("買わせる", "買う")
        assertCandidate("買わされる", "買う")
        assertCandidate("食べさせられた", "食べる")
        assertCandidate("話される", "話す")
        assertCandidate("書ける", "書く")
        assertCandidate("食べられます", "食べる")
    }

    @Test
    fun teShimauAndWhileForms() {
        assertCandidate("食べてしまった", "食べる")
        assertCandidate("飲んでしまった", "飲む")
        assertCandidate("書いてしまう", "書く")
        assertCandidate("読みながら", "読む")
        assertCandidate("歩きながら", "歩く")
    }

    @Test
    fun suruAndKuru() {
        assertFirstCandidate("した", "する")
        assertFirstCandidate("します", "する")
        assertCandidate("しなかった", "する")
        assertCandidate("しています", "する")
        assertCandidate("勉強しませんでした", "勉強する")
        assertCandidate("きた", "くる")
        assertCandidate("こなかった", "くる")
        assertCandidate("来ます", "来る")
        assertCandidate("来なかった", "来る")
        assertCandidate("来られる", "来る")
    }

    @Test
    fun iAdjectiveForms() {
        assertFirstCandidate("高かった", "高い")
        assertCandidate("高くなかった", "高い")
        assertCandidate("高くない", "高い")
        assertCandidate("高ければ", "高い")
        assertCandidate("高くて", "高い")
        assertCandidate("楽しかった", "楽しい")
        assertFirstCandidate("よかった", "いい")
    }

    @Test
    fun copulaEndingsAreStripped() {
        assertCandidate("学生です", "学生")
        assertCandidate("学生だった", "学生")
        assertCandidate("静かでしょう", "静か")
    }

    @Test
    fun candidatesAreDedupedAndExcludeTheSurface() {
        val actual = candidates("食べた")
        assertEquals(actual.distinct(), actual)
        assertFalse(actual.contains("食べた"))
    }

    @Test
    fun candidatesOfADictionaryFormDoNotContainIt() {
        assertFalse(candidates("食べる").contains("食べる"))
        assertFalse(candidates("くる").contains("くる"))
    }

    @Test
    fun emptyInputHasNoCandidates() {
        assertEquals(emptyList<String>(), candidates(""))
    }

    @Test
    fun continuativeStemFormsCoverIchidanGodanSuruAndKuru() {
        assertCandidate("惹きつけ", "惹きつける")
        assertCandidate("食べ", "食べる")
        assertFirstCandidate("買い", "買う")
        assertFirstCandidate("書き", "書く")
        assertFirstCandidate("泳ぎ", "泳ぐ")
        assertFirstCandidate("話し", "話す")
        assertFirstCandidate("待ち", "待つ")
        assertFirstCandidate("死に", "死ぬ")
        assertFirstCandidate("遊び", "遊ぶ")
        assertFirstCandidate("読み", "読む")
        assertFirstCandidate("取り", "取る")
        assertFirstCandidate("し", "する")
        assertFirstCandidate("き", "くる")
        assertFirstCandidate("来", "来る")
    }

    @Test
    fun continuativeStemsCarryAccurateWordTypesAndDoNotChainPastInitialSurface() {
        assertEquals(
            setOf(WordType.ICHIDAN),
            Deinflector.deinflect("惹きつけ").first { it.base == "惹きつける" }.wordTypes
        )
        assertEquals(
            setOf(WordType.GODAN_KU),
            Deinflector.deinflect("書き").first { it.base == "書く" }.wordTypes
        )
        assertEquals(
            setOf(WordType.SURU),
            Deinflector.deinflect("し").first { it.base == "する" }.wordTypes
        )
        assertEquals(
            setOf(WordType.KURU),
            Deinflector.deinflect("来").first { it.base == "来る" }.wordTypes
        )
        // Must not chain 食べる -> 食べるる or allow continuative stems when disabled.
        assertFalse(candidates("食べ").contains("食べるる"))
        assertFalse(Deinflector.candidates("惹きつけ", allowContinuativeStem = false).contains("惹きつける"))
    }
}
