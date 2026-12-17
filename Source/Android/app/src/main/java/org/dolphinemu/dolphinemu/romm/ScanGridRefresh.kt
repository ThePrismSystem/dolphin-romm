// SPDX-License-Identifier: GPL-2.0-or-later

package org.dolphinemu.dolphinemu.romm

import android.os.SystemClock
import org.dolphinemu.dolphinemu.model.GameFileCache

/**
 * Shows games in the game list while a scan is still adding them: [refresh] runs after a game is
 * added, at most once every [intervalMs]. Reading the whole RomM library takes minutes.
 */
class ScanGridRefresh(
    private val intervalMs: Long,
    private val clock: () -> Long,
    private val refresh: () -> Unit,
) {
    private var last = clock()

    fun onGameAdded() {
        val now = clock()
        if (now - last < intervalMs) return
        last = now
        refresh()
    }

    companion object {
        private const val INTERVAL_MS = 1000L

        /** Runs [update] on [cache], calling [refresh] on the updating thread as games are added. */
        fun <T> during(cache: GameFileCache, refresh: () -> Unit, update: () -> T): T {
            val throttle = ScanGridRefresh(INTERVAL_MS, SystemClock::elapsedRealtime, refresh)
            cache.gameAddedListener = throttle::onGameAdded
            try {
                return update()
            } finally {
                cache.gameAddedListener = null
            }
        }
    }
}
