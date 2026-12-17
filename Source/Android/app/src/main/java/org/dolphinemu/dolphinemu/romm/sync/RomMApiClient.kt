// SPDX-License-Identifier: GPL-2.0-or-later

package org.dolphinemu.dolphinemu.romm.sync

import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import org.dolphinemu.dolphinemu.romm.RemotePlatform
import org.dolphinemu.dolphinemu.romm.RomMCredentials
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.Base64
import java.util.UUID

/** The parts of RomM's REST API that save sync uses, authenticated with HTTP Basic. */
class RomMApiClient(private val credentials: RomMCredentials) {
    private val base = credentials.server.trimEnd('/')
    private val json = Json { ignoreUnknownKeys = true }
    private val assetList = ListSerializer(RemoteAsset.serializer())
    private val authorization = "Basic " + Base64.getEncoder().encodeToString(
        "${credentials.username}:${credentials.password}".toByteArray(Charsets.UTF_8)
    )

    fun listPlatforms(): List<RemotePlatform> =
        json.decodeFromString(ListSerializer(RemotePlatform.serializer()), String(request("GET", "/api/platforms")))

    fun listSaves(romId: Long): List<RemoteAsset> =
        json.decodeFromString(assetList, String(request("GET", "/api/saves?rom_id=$romId&slot=$SLOT")))

    fun listStates(romId: Long): List<RemoteAsset> =
        json.decodeFromString(assetList, String(request("GET", "/api/states?rom_id=$romId")))

    fun downloadSave(id: Long): ByteArray = request("GET", "/api/saves/$id/content")

    fun downloadState(id: Long): ByteArray = request("GET", "/api/states/$id/content")

    fun uploadSave(romId: Long, fileName: String, content: ByteArray): RemoteAsset =
        upload("/api/saves?rom_id=$romId&emulator=${RemoteSelection.EMULATOR}&slot=$SLOT", "saveFile", fileName, content)

    fun uploadState(romId: Long, fileName: String, content: ByteArray): RemoteAsset =
        upload("/api/states?rom_id=$romId&emulator=${RemoteSelection.EMULATOR}", "stateFile", fileName, content)

    private fun upload(path: String, field: String, fileName: String, content: ByteArray): RemoteAsset {
        val boundary = "romm-" + UUID.randomUUID()
        val safeName = fileName.replace("\"", "'").replace("\r", "").replace("\n", "")
        val head = "--$boundary\r\n" +
            "Content-Disposition: form-data; name=\"$field\"; filename=\"$safeName\"\r\n" +
            "Content-Type: application/octet-stream\r\n\r\n"
        val tail = "\r\n--$boundary--\r\n"
        val body = head.toByteArray(Charsets.UTF_8) + content + tail.toByteArray(Charsets.UTF_8)
        val response = request("POST", path, body, "multipart/form-data; boundary=$boundary")
        return json.decodeFromString(RemoteAsset.serializer(), String(response))
    }

    private fun request(method: String, path: String, body: ByteArray? = null, contentType: String? = null): ByteArray {
        val connection = URL(base + path).openConnection() as HttpURLConnection
        try {
            connection.requestMethod = method
            connection.connectTimeout = CONNECT_TIMEOUT_MS
            connection.readTimeout = READ_TIMEOUT_MS
            connection.instanceFollowRedirects = false
            connection.setRequestProperty("Authorization", authorization)
            connection.setRequestProperty("Accept", "application/json, */*")
            if (body != null) {
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", contentType)
                connection.setFixedLengthStreamingMode(body.size)
                connection.outputStream.use { it.write(body) }
            }
            val code = connection.responseCode
            if (code !in 200..299) {
                val detail = connection.errorStream?.use { String(it.readBytes()) }?.take(MAX_ERROR_CHARS) ?: ""
                throw RomMHttpException(code, "$method ${path.substringBefore('?')}: HTTP $code $detail")
            }
            return connection.inputStream.use { it.readBytes() }
        } finally {
            connection.disconnect()
        }
    }

    companion object {
        const val SLOT = "autosave"
        private const val CONNECT_TIMEOUT_MS = 8_000
        private const val READ_TIMEOUT_MS = 60_000
        private const val MAX_ERROR_CHARS = 200
    }
}

class RomMHttpException(val code: Int, message: String) : IOException(message)
