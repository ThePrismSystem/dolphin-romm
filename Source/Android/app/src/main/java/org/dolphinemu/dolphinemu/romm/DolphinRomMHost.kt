// SPDX-License-Identifier: GPL-2.0-or-later

package org.dolphinemu.dolphinemu.romm

import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Observer
import androidx.lifecycle.asFlow
import io.github.theprismsystem.romm.RomMHost
import kotlinx.coroutines.flow.first
import org.dolphinemu.dolphinemu.services.GameFileCacheManager
import org.dolphinemu.dolphinemu.utils.DirectoryInitialization
import org.dolphinemu.dolphinemu.utils.DirectoryInitialization.DirectoryInitializationState
import org.dolphinemu.dolphinemu.utils.ThemeHelper
import java.io.File

/** What the RomM kit needs from Dolphin. */
object DolphinRomMHost : RomMHost {
    override val platformsJson = """["ngc","wii"]"""

    /**
     * Tuned for the game list reading a little of many games at once as well as for play: small
     * blocks so a header read doesn't download a whole mebibyte, one request slot per game the list
     * reads at a time (GameFileCache's VIRTUAL_GAMES_READ_AT_ONCE), read-ahead kept at 64 MiB, and
     * the whole-game download starting only once a game has been open a while, as when playing.
     */
    override val engineTuningJson = """{"cache":{"block_size_mib":0.25,"foreground_slots":8,""" +
        """"background_workers":4,"read_ahead":{"maximum_blocks":256},""" +
        """"progressive":{"minimum_open_seconds":5.0,"minimum_read_calls":64}}}"""

    override val tabsBySlug = DolphinRomMRules.TABS_BY_SLUG

    override val supportsSaveStates = true

    override fun userDirectory(): File = File(DirectoryInitialization.getUserDirectory())

    /**
     * Dolphin's user directory isn't set up right away (after an update, Dolphin first copies its
     * system files); RomM's stored listing read before then comes back empty.
     */
    override fun directoriesReady(): Boolean = DirectoryInitialization.areDolphinDirectoriesReady()

    override suspend fun awaitDirectories() {
        DirectoryInitialization.getDolphinDirectoriesState().asFlow()
            .first { it == DirectoryInitializationState.DOLPHIN_DIRECTORIES_INITIALIZED }
    }

    /** Rescans the game list, waiting for a rescan already in progress to finish first. */
    override fun requestLibraryRescan() {
        val rescanning = GameFileCacheManager.isRescanning()
        if (rescanning.value != true) {
            GameFileCacheManager.startRescan()
            return
        }
        rescanning.observeForever(object : Observer<Boolean> {
            override fun onChanged(value: Boolean) {
                if (!value) {
                    rescanning.removeObserver(this)
                    GameFileCacheManager.startRescan()
                }
            }
        })
    }

    override fun isSupportedFileName(name: String): Boolean = DolphinRomMRules.isSupportedFileName(name)

    override fun applyTheme(activity: AppCompatActivity) = ThemeHelper.setTheme(activity)
}
