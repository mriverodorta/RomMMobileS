package com.rommmobile.app.data.repo

import com.rommmobile.app.core.network.ServerStore
import com.rommmobile.app.core.network.apiCall
import com.rommmobile.app.core.storage.FileGateway
import com.rommmobile.app.core.storage.FileInfo
import com.rommmobile.app.core.util.FileLogger
import com.rommmobile.app.data.api.RommApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.Json
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton

private val SHA1_PATTERN = Regex("[0-9a-fA-F]{40}")

internal const val UNMATCHED_ROM_PREFIX = "/unmatched/"

internal data class LocalRomMatch(val nameKey: String, val sha1: String?)

/** Rebuilds title aliases from the same filename rule used when downloading. */
internal class LocalRomCatalog(roms: List<Rom>) {
    private data class Candidate(val id: Int, val nameKey: String, val size: Long, val sha1: String?)

    private val byFilename = buildMap<String, MutableList<Candidate>> {
        for (rom in roms) {
            if (rom.missingFromFs || rom.hasMultipleFiles) continue
            val original = rom.originalFileName() ?: continue
            val member = rom.files.singleOrNull()
            val candidate = Candidate(
                rom.id, rom.nameKey,
                member?.sizeBytes?.takeIf { it > 0 } ?: rom.sizeBytes,
                listOfNotNull(member?.sha1, rom.sha1).firstOrNull { it.matches(SHA1_PATTERN) },
            )
            for (name in setOf(original.lowercase(), titleFileName(rom.name, original).lowercase())) {
                getOrPut(name) { mutableListOf() }.add(candidate)
            }
        }
    }

    /** Null means the normal filename index is sufficient. A different key requires a unique hash match. */
    suspend fun recognize(file: FileInfo, readSha1: suspend () -> String?): LocalRomMatch? {
        if (file.isDirectory) return null
        val candidates = byFilename[file.name.lowercase()].orEmpty().distinctBy { it.id }
        val normalKey = Rom.nameKeyOf(file.name)
        if (candidates.isEmpty() || candidates.size == 1 && candidates.single().nameKey == normalKey) return null
        val possible = candidates.filter { it.sha1 != null && (it.size <= 0 || it.size == file.sizeBytes) }
        val sha1 = if (possible.isEmpty()) null else readSha1()
        val match = possible.singleOrNull { sha1 != null && it.sha1.equals(sha1, ignoreCase = true) }
        // A title may also be another revision's original filename. Keep an unverified file
        // in the local index, but prevent it from claiming any game's installed badge.
        return LocalRomMatch(match?.nameKey ?: "$UNMATCHED_ROM_PREFIX${file.name}", sha1)
    }
}

@Singleton
class LocalRomRecognition @Inject constructor(
    private val api: RommApi,
    private val platforms: PlatformRepository,
    private val server: ServerStore,
    private val json: Json,
    private val log: FileLogger,
) {
    private data class CachedCatalog(val server: String, val ids: List<Int>, val expires: Long, val catalog: LocalRomCatalog)
    // Accessed under LocalLibraryRepository's scan lock.
    private val catalogs = mutableMapOf<String, CachedCatalog>()
    private var retryAfter = 0L

    internal fun source(gateway: FileGateway): String = "${gateway.root.serialize()}\n${server.config.value.baseUrl.orEmpty()}"

    internal suspend fun catalog(slug: String, refresh: Boolean): LocalRomCatalog? {
        val address = server.config.value.baseUrl ?: return null
        val ids = platforms.all().filter { it.slug == slug }.map { it.id }.sorted()
        if (ids.isEmpty()) return null
        val now = System.currentTimeMillis()
        if (!refresh) {
            catalogs[slug]?.takeIf { it.server == address && it.ids == ids && it.expires > now }?.let { return it.catalog }
        }
        if (now < retryAfter) return null
        val result = apiCall {
            val roms = mutableListOf<Rom>()
            var offset = 0
            do {
                val page = api.roms(platformIds = ids, limit = 200, offset = offset, groupByMetaId = false,
                    withCharIndex = false, withTotal = false, withFiles = true).items
                roms += page.map { it.toEntity(json, now).toModel(null, json) }
                offset += page.size
            } while (page.size == 200)
            LocalRomCatalog(roms)
        }
        if (server.config.value.baseUrl != address) return null
        return result.onSuccess { catalogs[slug] = CachedCatalog(address, ids, now + 5 * 60_000, it) }
            .onFailure {
                // One failed request is enough during an offline scan of many platforms.
                retryAfter = System.currentTimeMillis() + 15_000
                log.w("LocalLib", "ROM catalog unavailable for $slug: ${it.message}")
            }.getOrNull()
    }
}

/** Hash only plausible title aliases, streaming large ROMs and detecting concurrent changes. */
internal suspend fun localFileSha1(gateway: FileGateway, dir: String, file: FileInfo): String? {
    val coroutine = currentCoroutineContext()
    return try {
        val digest = MessageDigest.getInstance("SHA-1")
        val size = gateway.openInput(dir, file.name)?.use { input ->
            val buffer = ByteArray(256 * 1024)
            var read = 0L
            while (true) {
                coroutine.ensureActive()
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
                read += count
            }
            read
        } ?: return null
        if (size != file.sizeBytes || gateway.list(dir).none { it == file }) return null
        digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
    } catch (c: CancellationException) {
        throw c
    } catch (_: Exception) {
        null
    }
}
