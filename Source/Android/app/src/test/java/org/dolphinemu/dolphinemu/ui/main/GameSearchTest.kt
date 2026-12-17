// SPDX-License-Identifier: GPL-2.0-or-later

package org.dolphinemu.dolphinemu.ui.main

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GameSearchTest {
    @Test
    fun aBlankQueryMatchesEveryGame() {
        assertTrue(GameSearch.matches("", "Super Mario Sunshine", "GMSE01"))
        assertTrue(GameSearch.matches("   ", "Super Mario Sunshine", "GMSE01"))
    }

    @Test
    fun ignoresCase() {
        assertTrue(GameSearch.matches("mario", "Super Mario Sunshine", "GMSE01"))
        assertTrue(GameSearch.matches("SUNSHINE", "Super Mario Sunshine", "GMSE01"))
    }

    @Test
    fun everyWordMustAppearInAnyOrder() {
        assertTrue(GameSearch.matches("kart mario", "Mario Kart: Double Dash!!", "GM4E01"))
        assertFalse(GameSearch.matches("mario zelda", "Mario Kart: Double Dash!!", "GM4E01"))
    }

    @Test
    fun ignoresAccentsInTheQueryAndTheTitle() {
        assertTrue(GameSearch.matches("pokemon", "Pokémon Colosseum", "GC6E01"))
        assertTrue(GameSearch.matches("Pokémon", "Pokemon Box: Ruby & Sapphire", "GPXE01"))
    }

    @Test
    fun matchesTheGameId() {
        assertTrue(GameSearch.matches("gafe01", "Animal Crossing", "GAFE01"))
        assertTrue(GameSearch.matches("animal GAFE", "Animal Crossing", "GAFE01"))
    }

    @Test
    fun aWordMustMatchWithinTheTitleOrTheIdAlone() {
        assertFalse(GameSearch.matches("crossinggafe", "Animal Crossing", "GAFE01"))
    }
}
