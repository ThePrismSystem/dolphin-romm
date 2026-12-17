// SPDX-License-Identifier: GPL-2.0-or-later

package org.dolphinemu.dolphinemu.ui.main

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LetterBarTest {
    // In grid order: by title, ignoring case, so digits come first and symbols after Z.
    private val titles =
        listOf("007: Nightfire", "1080 Avalanche", "Animal Crossing", "Mario Kart", "Metroid Prime", "Zelda", "[Prototype]")

    @Test
    fun aTitleFilesUnderItsFirstLetterWithoutAccents() {
        assertEquals('P', LetterBar.letterOf("Pokémon Colosseum"))
        assertEquals('E', LetterBar.letterOf("Échec"))
        assertEquals('M', LetterBar.letterOf("mario"))
    }

    @Test
    fun titlesStartingWithAnythingElseFileUnderHash() {
        assertEquals('#', LetterBar.letterOf("007: Nightfire"))
        assertEquals('#', LetterBar.letterOf("[Prototype]"))
        assertEquals('#', LetterBar.letterOf(""))
    }

    @Test
    fun aLetterStartsAtItsFirstTitle() {
        assertEquals(0, LetterBar.positionOf('#', titles))
        assertEquals(2, LetterBar.positionOf('A', titles))
        assertEquals(3, LetterBar.positionOf('M', titles))
    }

    @Test
    fun aLetterWithoutTitlesGoesToTheNextLetterThatHasSome() {
        assertEquals(5, LetterBar.positionOf('N', titles))
    }

    @Test
    fun aLetterPastTheLastTitleGoesToTheEnd() {
        assertEquals(1, LetterBar.positionOf('Z', listOf("Animal Crossing", "Mario Kart")))
        assertNull(LetterBar.positionOf('A', emptyList()))
    }

    @Test
    fun theLetterUnderAFingerFollowsItAcrossTheBar() {
        assertEquals('#', LetterBar.letterAt(0f, 270f))
        assertEquals('A', LetterBar.letterAt(15f, 270f))
        assertEquals('Z', LetterBar.letterAt(269f, 270f))
        assertEquals('#', LetterBar.letterAt(-40f, 270f))
        assertEquals('Z', LetterBar.letterAt(400f, 270f))
    }
}
