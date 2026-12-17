// SPDX-License-Identifier: GPL-2.0-or-later

package org.dolphinemu.dolphinemu.ui.main

import android.view.MenuItem
import android.view.inputmethod.EditorInfo
import androidx.appcompat.widget.SearchView
import org.dolphinemu.dolphinemu.R
import org.dolphinemu.dolphinemu.model.GameFile
import org.dolphinemu.dolphinemu.services.GameFileCacheManager
import java.text.Normalizer

/** Filters the game grid's tabs by the text typed into the game list's search box. */
object GameSearch {
    private val ACCENTS = Regex("\\p{M}+")
    private val SPACES = Regex("\\s+")

    /** The search text; blank shows every game. Main thread only. */
    var query = ""
        private set

    fun filter(games: List<GameFile>): List<GameFile> {
        if (query.isBlank()) return games
        val titleDatabase = GameFileCacheManager.getTitleDatabase()
        return games.filter { matches(query, it.getTitle(titleDatabase), it.getGameId()) }
    }

    /** Whether every word of [query] appears in [title] or [gameId], ignoring case and accents. */
    fun matches(query: String, title: String, gameId: String): Boolean {
        val foldedTitle = fold(title)
        val foldedId = fold(gameId)
        return fold(query).split(SPACES)
            .filter { it.isNotEmpty() }
            .all { it in foldedTitle || it in foldedId }
    }

    private fun fold(text: String): String =
        Normalizer.normalize(text, Normalizer.Form.NFD).replace(ACCENTS, "").lowercase()

    /** Sets up the search action of the game list's menu; [onChange] shows the games again. */
    fun attach(item: MenuItem, onChange: () -> Unit) {
        val searchView = item.actionView as SearchView
        searchView.queryHint = searchView.context.getString(R.string.game_search_hint)
        // Keep the grid visible while typing in landscape, so the results show as they change.
        searchView.imeOptions = searchView.imeOptions or
            EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_FULLSCREEN
        if (query.isNotEmpty()) {
            // The activity was recreated (rotation, theme change) while a search was showing.
            item.expandActionView()
            searchView.setQuery(query, false)
        }
        searchView.setOnQueryTextListener(object : SearchView.OnQueryTextListener {
            override fun onQueryTextSubmit(text: String): Boolean {
                searchView.clearFocus()
                return true
            }

            override fun onQueryTextChange(text: String): Boolean {
                update(text, onChange)
                return true
            }
        })
        item.setOnActionExpandListener(object : MenuItem.OnActionExpandListener {
            override fun onMenuItemActionExpand(item: MenuItem) = true

            override fun onMenuItemActionCollapse(item: MenuItem): Boolean {
                update("", onChange)
                return true
            }
        })
    }

    private fun update(text: String, onChange: () -> Unit) {
        if (text == query) return
        query = text
        onChange()
    }
}
