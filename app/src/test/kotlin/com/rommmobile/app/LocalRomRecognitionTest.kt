package com.rommmobile.app

import com.google.common.truth.Truth.assertThat
import com.rommmobile.app.core.storage.FileInfo
import com.rommmobile.app.data.api.RomDto
import com.rommmobile.app.data.api.RomFileDto
import com.rommmobile.app.data.repo.LocalRomCatalog
import com.rommmobile.app.data.repo.toEntity
import com.rommmobile.app.data.repo.toModel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Test

class LocalRomRecognitionTest {
    private val usaHash = "a".repeat(40)
    private val europeHash = "b".repeat(40)
    private val usa = RomDto(1, name = "Kirby's Avalanche", fsName = "Kirbys Avalanche (USA).sfc",
        fsSizeBytes = 1024, sha1Hash = usaHash)
    private val europe = usa.copy(id = 2, fsName = "Kirbys Avalanche (Europe).sfc", sha1Hash = europeHash)
    private fun catalog(vararg roms: RomDto) = LocalRomCatalog(roms.map { it.toEntity(Json, 0).toModel(null, Json) })
    private fun file(name: String, size: Long = 1024) = FileInfo(name, false, size, 123)

    @Test fun titleNamedRomRecognizedAfterReinstall() = runBlocking {
        val match = catalog(usa).recognize(file("Kirby's Avalanche.sfc")) { usaHash }
        assertThat(match?.nameKey).isEqualTo("kirbys avalanche (usa)")
        assertThat(match?.sha1).isEqualTo(usaHash)
    }

    @Test fun equalTitlesSelectOnlyTheMatchingRevision() = runBlocking {
        val match = catalog(usa, europe).recognize(file("Kirby's Avalanche.sfc")) { europeHash }
        assertThat(match?.nameKey).isEqualTo("kirbys avalanche (europe)")
        val ambiguous = catalog(usa, europe.copy(sha1Hash = usaHash)).recognize(file("Kirby's Avalanche.sfc")) { usaHash }
        assertThat(ambiguous?.nameKey).startsWith("/unmatched/")
    }

    @Test fun sameNameAsAnotherOriginalRequiresHashProof() = runBlocking {
        val other = europe.copy(fsName = "Kirby's Avalanche.sfc")
        val matcher = catalog(usa, other)
        assertThat(matcher.recognize(file("Kirby's Avalanche.sfc")) { usaHash }?.nameKey).isEqualTo("kirbys avalanche (usa)")
        assertThat(matcher.recognize(file("Kirby's Avalanche.sfc")) { europeHash }?.nameKey).isEqualTo("kirby's avalanche")
        assertThat(matcher.recognize(file("Kirby's Avalanche.sfc")) { "c".repeat(40) }?.nameKey).startsWith("/unmatched/")
    }

    @Test fun originalNamesAndUnlikelySizesAvoidHashing() = runBlocking {
        assertThat(catalog(usa).recognize(file("Kirbys Avalanche (USA).sfc")) { error("Unnecessary hash") }).isNull()
        assertThat(catalog(usa).recognize(file("Kirby's Avalanche.sfc", 20)) { error("Unnecessary hash") }?.nameKey).startsWith("/unmatched/")
        assertThat(catalog(usa.copy(sha1Hash = null)).recognize(file("Kirby's Avalanche.sfc")) { error("No server hash") }?.nameKey).startsWith("/unmatched/")
    }

    @Test fun nestedSingleMemberUsesCanonicalFolderKey() = runBlocking {
        val nested = RomDto(3, name = "Nova: Pilot", fsName = "Pilot v1.2", hasNestedSingleFile = true,
            files = listOf(RomFileDto(10, fileName = "Pilot (USA).nds", fileSizeBytes = 1024, sha1Hash = usaHash)))
        val matcher = catalog(nested)
        assertThat(matcher.recognize(file("Nova Pilot.nds")) { usaHash }?.nameKey).isEqualTo("pilot v1.2")
        assertThat(matcher.recognize(file("Pilot (USA).nds")) { usaHash }?.nameKey).isEqualTo("pilot v1.2")
    }
}
