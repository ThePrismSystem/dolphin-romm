// SPDX-License-Identifier: GPL-2.0-or-later

package org.dolphinemu.dolphinemu.romm.sync

import io.github.theprismsystem.romm.RomMManager
import io.github.theprismsystem.romm.sync.SaveAdapter
import io.github.theprismsystem.romm.sync.SaveMember
import io.github.theprismsystem.romm.sync.SaveSets
import io.github.theprismsystem.romm.sync.SaveTarget
import org.dolphinemu.dolphinemu.romm.DolphinRomMLibrary
import org.dolphinemu.dolphinemu.services.GameFileCacheManager
import org.dolphinemu.dolphinemu.ui.platform.Platform
import org.dolphinemu.dolphinemu.utils.DirectoryInitialization
import java.io.File
import java.io.InputStream

/** Which files make up a GameCube or Wii game's save, and which archive entries may be written. */
object DolphinSaveSets {
    private val GC_MEMBER = Regex("""^GC/(USA|EUR|JAP)/Card [AB]/[^/]+\.gci$""", RegexOption.IGNORE_CASE)
    private val WII_TITLE_TYPES = listOf("00010000", "00010001", "00010004")
    private const val GCI_ID_LENGTH = 6

    /** GCI files on the GameCube folder cards whose header names this game and maker. */
    fun gameCubeMembers(userDir: File, gameId: String): List<SaveMember> {
        if (gameId.length < GCI_ID_LENGTH) return emptyList()
        val wanted = gameId.substring(0, GCI_ID_LENGTH).toByteArray(Charsets.US_ASCII)
        val gc = File(userDir, "GC")
        return (gc.listFiles() ?: emptyArray())
            .filter { it.isDirectory }
            .flatMap { region ->
                listOf("Card A", "Card B").flatMap { card ->
                    (File(region, card).listFiles() ?: emptyArray()).filter { file ->
                        file.isFile && file.name.endsWith(".gci", ignoreCase = true) &&
                            readHeader(file, GCI_ID_LENGTH)?.contentEquals(wanted) == true
                    }.map { SaveMember("GC/${region.name}/$card/${it.name}", it) }
                }
            }
            .filter { isGameCubeMember(it.name) }
            .sortedBy { it.name }
    }

    /** Everything under the title's `data` folder in the emulated NAND. */
    fun wiiMembers(nandRoot: File, gameId: String, isWad: Boolean): List<SaveMember> {
        val dataPrefix = wiiDataPrefix(nandRoot, gameId, isWad) ?: return emptyList()
        val data = File(nandRoot, dataPrefix)
        if (!data.isDirectory) return emptyList()
        return data.walkTopDown()
            .filter { it.isFile }
            .map { SaveMember("$dataPrefix/${it.relativeTo(data).invariantSeparatorsPath}", it) }
            .sortedBy { it.name }
            .toList()
    }

    /** `title/<type>/<id>/data` for this game, preferring a title folder that already exists. */
    fun wiiDataPrefix(nandRoot: File, gameId: String, isWad: Boolean): String? {
        if (gameId.length < 4) return null
        val low = gameId.substring(0, 4).toByteArray(Charsets.US_ASCII).joinToString("") { "%02x".format(it) }
        val existing = WII_TITLE_TYPES.firstOrNull { File(nandRoot, "title/$it/$low").isDirectory }
        val type = existing ?: if (isWad) "00010001" else "00010000"
        return "title/$type/$low/data"
    }

    fun isGameCubeMember(name: String): Boolean = GC_MEMBER.matches(name) && SaveSets.isSafeRelative(name)

    fun isWiiMember(name: String, dataPrefix: String): Boolean =
        name.startsWith("$dataPrefix/") && name.length > dataPrefix.length + 1 && SaveSets.isSafeRelative(name)

    private fun readHeader(file: File, length: Int): ByteArray? = runCatching {
        file.inputStream().use { input ->
            val header = ByteArray(length)
            if (input.readFully(header) == length) header else null
        }
    }.getOrNull()

    private fun InputStream.readFully(buffer: ByteArray): Int {
        var total = 0
        while (total < buffer.size) {
            val count = read(buffer, total, buffer.size - total)
            if (count < 0) break
            total += count
        }
        return total
    }
}

/**
 * Dolphin's saves for the RomM kit: GCI files on the folder memory cards for GameCube games, the
 * title's NAND data folder for Wii games, and save states. A target's [SaveTarget.detail] is the
 * game's Dolphin platform number.
 */
object DolphinSaveAdapter : SaveAdapter {
    override val emulator = "dolphin"
    override val stateSlots = 10

    override fun target(path: String): SaveTarget? {
        val game = runCatching { GameFileCacheManager.addOrGet(path) }.getOrNull() ?: return null
        val gameId = game.getGameId().ifEmpty { return null }
        // A streamed game knows its ROM directly; any other game is matched by game ID and file name.
        val romId = RomMManager.romIdFor(path, gameId) ?: return null
        val fileName = RomMManager.fileForPath(path)?.filename ?: RomMManager.linkFor(path, gameId)?.fileName ?: gameId
        val title = runCatching { game.getTitle(GameFileCacheManager.getTitleDatabase()) }.getOrNull() ?: gameId
        return SaveTarget(
            gameId, romId, title, fileName.substringBeforeLast('.'),
            detail = game.getPlatform().toString(),
            savesOf = DolphinRomMLibrary.savesOf(game, romId),
        )
    }

    override fun saveRoot(target: SaveTarget): File = if (isGameCube(target)) userDir() else File(userDir(), "Wii")

    override fun saveMembers(target: SaveTarget): List<SaveMember> =
        if (isGameCube(target)) DolphinSaveSets.gameCubeMembers(userDir(), target.key)
        else DolphinSaveSets.wiiMembers(saveRoot(target), target.key, isWad(target))

    override fun accepts(target: SaveTarget, entryName: String): Boolean {
        if (isGameCube(target)) return DolphinSaveSets.isGameCubeMember(entryName)
        val prefix = DolphinSaveSets.wiiDataPrefix(saveRoot(target), target.key, isWad(target)) ?: return false
        return DolphinSaveSets.isWiiMember(entryName, prefix)
    }

    override fun stateFile(target: SaveTarget, slot: Int): File =
        File(userDir(), "StateSaves/${target.key}.s%02d".format(slot))

    private fun userDir() = File(DirectoryInitialization.getUserDirectory())

    private fun platform(target: SaveTarget): Int? = target.detail.toIntOrNull()

    private fun isGameCube(target: SaveTarget): Boolean =
        platform(target) == Platform.GAMECUBE.toInt() || platform(target) == Platform.TRIFORCE.toInt()

    private fun isWad(target: SaveTarget): Boolean = platform(target) == Platform.WIIWARE.toInt()
}
