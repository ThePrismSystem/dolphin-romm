// SPDX-License-Identifier: GPL-2.0-or-later

package org.dolphinemu.dolphinemu.romm

import org.junit.Assert.assertEquals
import org.junit.Test

class ScanGridRefreshTest {
    private var now = 0L
    private var refreshes = 0
    private val refresh = ScanGridRefresh(intervalMs = 1000, clock = { now }) { refreshes++ }

    @Test
    fun doesNotRefreshForGamesAddedWithinTheInterval() {
        now = 999
        refresh.onGameAdded()
        assertEquals(0, refreshes)
    }

    @Test
    fun refreshesOnceTheIntervalHasPassed() {
        now = 1000
        refresh.onGameAdded()
        now = 1500
        refresh.onGameAdded()
        now = 2000
        refresh.onGameAdded()
        assertEquals(2, refreshes)
    }
}
