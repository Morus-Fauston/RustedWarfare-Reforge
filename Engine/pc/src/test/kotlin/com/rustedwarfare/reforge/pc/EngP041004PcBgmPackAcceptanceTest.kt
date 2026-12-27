package com.rustedwarfare.reforge.pc

import com.rustedwarfare.reforge.client.UserSettings
import com.rustedwarfare.reforge.client.assets.ResourceSoundComposer
import com.rustedwarfare.reforge.client.assets.ResourcePackSelection
import java.nio.file.Files
import java.nio.file.Paths
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

class EngP041004PcBgmPackAcceptanceTest {
    private fun tinyOggFixtureBytes(): ByteArray {
        val candidates = listOf(
            Paths.get("SimulationTest/public/inputs/resource-sound-packs/user-tone.ogg"),
            Paths.get("../SimulationTest/public/inputs/resource-sound-packs/user-tone.ogg"),
            Paths.get("../../SimulationTest/public/inputs/resource-sound-packs/user-tone.ogg"),
        )
        val file = checkNotNull(candidates.firstOrNull { Files.isRegularFile(it) }) {
            "Missing user-tone.ogg fixture"
        }
        return Files.readAllBytes(file)
    }

    @Test
    fun format4ExternalResourcePackWithBgmJsonAndOggSurvivesPcAcceptedCustodyAndDetectsTampering() {
        ResourceImagePackApplicationFixture().use { fixture ->
            val sourcePack = fixture.create("custom:bgm-ost", listOf(OwnPackImage("reforge:units/c_tank/body"))).manifest.parent
            val manifest = sourcePack.resolve("pack.json")
            Files.writeString(
                manifest,
                Files.readString(manifest).replace("\"requiresResourceFormat\":1", "\"requiresResourceFormat\":4"),
            )
            val soundsDir = Files.createDirectories(sourcePack.resolve("sounds"))
            val oggBytes = tinyOggFixtureBytes()
            Files.write(soundsDir.resolve("shell-theme.ogg"), oggBytes)
            Files.write(soundsDir.resolve("battle-theme.ogg"), oggBytes)
            Files.writeString(
                soundsDir.resolve("bgm.json"),
                """
                {
                  "formatVersion": 1,
                  "slots": {
                    "shell": [
                      { "id": "custom:bgm/shell", "file": "shell-theme.ogg", "gain": 0.9, "loopStartSec": 0.0 }
                    ],
                    "match": [
                      { "id": "custom:bgm/battle", "file": "battle-theme.ogg", "gain": 1.0, "loopStartSec": 4.0 }
                    ],
                    "settlementVictory": [],
                    "settlementDefeat": []
                  }
                }
                """.trimIndent(),
            )

            val backend = fixture.backend()
            val accepted = backend.checkImagePack(sourcePack)
            val selection = backend.initialSelection.copy(
                packs = ResourcePackSelection(listOf(accepted.catalogEntry), listOf(accepted.metadata.id.value)),
            )
            // Remove source directory to prove PcAcceptedResourceStore custody preserves sounds/bgm.json & .ogg files!
            Files.move(sourcePack, sourcePack.resolveSibling("removed-bgm-source"))

            val prepared = backend.prepare(selection)
            prepared.verifyForPublication()

            val heldBgmJson = accepted.manifest.parent.resolve("sounds/bgm.json")
            val heldShellOgg = accepted.manifest.parent.resolve("sounds/shell-theme.ogg")
            val heldBattleOgg = accepted.manifest.parent.resolve("sounds/battle-theme.ogg")
            assertTrue(Files.isRegularFile(heldBgmJson), "Accepted custody must preserve sounds/bgm.json")
            assertTrue(Files.isRegularFile(heldShellOgg), "Accepted custody must preserve shell-theme.ogg")
            assertTrue(Files.isRegularFile(heldBattleOgg), "Accepted custody must preserve battle-theme.ogg")

            val shell = ResourceSoundComposer.Bgm.resolveEnabledPackTracks(
                enabledPackIdsHighToLow = listOf(accepted.metadata.id.value, UserSettings.BASE_RESOURCE_PACK_ID),
                packManifestPaths = mapOf(accepted.metadata.id.value to accepted.manifest),
                slotWireKey = "shell",
            ).single()
            assertEquals("custom:bgm/shell", shell.id)
            assertEquals(heldShellOgg.toRealPath(), checkNotNull(shell.localFile).toRealPath())

            val match = ResourceSoundComposer.Bgm.resolveEnabledPackTracks(
                enabledPackIdsHighToLow = listOf(accepted.metadata.id.value, UserSettings.BASE_RESOURCE_PACK_ID),
                packManifestPaths = mapOf(accepted.metadata.id.value to accepted.manifest),
                slotWireKey = "match",
            ).single()
            assertEquals("custom:bgm/battle", match.id)
            assertEquals(4.0, match.loopStartSec, 1e-6)

            // Tampering with held .ogg MUST fail HMAC/SHA-256 verification!
            Files.write(heldBattleOgg, byteArrayOf(1, 2, 3, 4))
            val ex = assertFailsWith<IllegalArgumentException> { prepared.verifyForPublication() }
            assertTrue(ex.message.orEmpty().contains("RESOURCE_PACK_ACCEPTANCE_INVALID"))
        }
    }
}
