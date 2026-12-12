package com.rustedwarfare.reforge.pc

import com.rustedwarfare.reforge.client.assets.PreparedResourceSound
import com.rustedwarfare.reforge.client.assets.ResourceId
import com.rustedwarfare.reforge.client.assets.ResourceSoundEvent
import com.rustedwarfare.reforge.client.assets.ResourceSoundManifest
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW

internal class PcPreparedBaseSounds(val sounds: Map<ResourceId, PreparedResourceSound>,
    val events: Map<ResourceId, ResourceSoundEvent>, private val fixed: PcPreparedVisualAssets) {
    fun verify() = fixed.verify()
}

/** Bundled owned audio uses the same typed fixed-generation publisher as user packs. */
internal class PcBaseSoundResources(private val cacheRoot: Path) {
    private val prepared by lazy { prepareOnce() }
    fun prepare(): PcPreparedBaseSounds = prepared.also { it.verify() }
    private fun resource(name: String) = requireNotNull(javaClass.getResourceAsStream("/sounds/$name")) {
        "PREPARE_FAILED: missing bundled sound $name"
    }.use { it.readNBytes(PcmAudioDecoder.MAX_BYTES + 1) }

    private fun prepareOnce(): PcPreparedBaseSounds {
        checkVisualCancellation()
        val metadata = resource("sounds.json")
        val declarations = ResourceSoundManifest.read(metadata, "bundled/sounds.json")
        val expected = linkedMapOf(
            "tank-fire" to "8b8834f77d3c72967b93c5f473a89b1655bad372be9ff9077583954a1a17e6b2",
            "naval-main-fire" to "e4e2740c24afcfc46dd0a1f6f922cc9f5a0339285898795cbabb694441c4ac07",
            "naval-missile-fire" to "57adb09337bf309c5bbb044495f369dfa750022f383f56a4d95a6039b1d4fa24",
            "nuke-launch" to "cc4a31bfb8504bbb4c2b58d44fba59c9f69821784ec26b9c5be294eb4d17c9a6",
            "nuke-explode" to "c85ec199148fc6216044591567b89f688298c81067b148091aab72fdcef12ca7",
            "cannon-fire" to "5a0b1a1b2ec90075dff6d574a599e5f22cc4f71d5816bc19bfc7cd81d0999156",
            "gun-fire" to "cafc525b636b5b43837c7d5ab09229e583d0d922599c67f8b228692752dc1e62",
            "autocannon-fire" to "f85ede3589dfbf9f2e6fc82273aa9544e6f3b3585bbec14381427a0dd1bc091d",
            "heavy-autocannon-fire" to "4cd8c8f3517d6f4f8e22d768b6174cef8e75c6b8b709dddd50f74ceabe08eb3d",
            "flak-cannon-fire" to "638ea5a181bd51eff74f7f563f48d1f4f7f5ee81ad9c080d33fd1379585e215c",
            "missile-hit" to "e37027da08a5039560686e593dc139238e586fac92110b190d330f56e27c867a",
            "plasma-fire" to "c5cd32b92e4eb10d719bb2c3632746f9781244c17faae29e4352dfa970c61925",
            "heavy-plasma-fire" to "9c47c7e960172c58c8d16068d03f1cc8eb23376598f4bd13d6da9674a8778c3c",
            "lightning-burst" to "61af688feba1a80ae9f33bc7786c2fa3edda5c1eb7b3b035eb4dd08a4de25733",
            "laser-deflect-charge" to "79e4da68ab8ce3e7122854244dfa5e85bdb5ab4e0f505b8c772075ca8583fb4b",
            "point-defense-intercept" to "700da4d47bf666fe9fdbf2c6e8b71ea6c650381d1f395340b27d54e92277affd",
            "unit-explode" to "08fadde3ad93a920b0cfe5b7d6ca907fe5323a1d0b4f4f9ee75d29da18bb7232",
            "unit-explode-small" to "028be9e5a40893da66a8687582c38fe92f2b200acb9f4d4411789660af492eeb",
            "building-explode" to "1a6d975044e9c2a3c52fc9c1ba336b0a587e78b9a0295d710d4ad008deac0d1e",
            "bug-die" to "fe7a9d02c29fc64d4dfbc0556e29180eb6c8f027e8fc99807a123b8553b7f62f",
            "bug-attack" to "0a2c597b32a11b57adf649c602e12c4900a394ed2cd687d182269cef1fa656f2",
            "order-move" to "4aa7bfa907364dc9be2b48e87c7d59675a3875ec6af1a407de4cff7d25f78e36",
            "order-attack" to "10475dd9c7d81b12432edff72b4578e5894758202344da2f51fe65b302031837",
            "order-attack-alt" to "ea1c16c1e60e8dd1d6727511b4b66b38fa0f24f7c3c98b3b2e70ad2f96c7d32b",
            "ui-click" to "3cb9d059449a6822a15c35f86a056f098ba915354e53db1cf3c5c9ca350654f2",
            "ui-queue-add" to "eb9bb3b0ef8bbe4d3e93a81ae8223189914ed26c2886a04cfdf59d8d0d659950",
            "ui-queue-remove" to "0928ffd2efa5d7f6e91125f0200fb3fb36cfea071c7ea4bc992ecd5607a17880",
            "ui-error" to "19dcc612b0664fcfac51217ae52e398e19508e7222df5af55637c03506812f80",
            "alert-warning" to "0bcbd8a9f3b8d6c4d6b83a32d7efa885a1752d2b85edfc384864b83dea35254a",
            "ui-message" to "cd9d9fe8017c329530f4530175ff5f4da4448906d63e782a1e29dfed27e29ee9",
            "ui-tab-switch" to "ba8e64803979f3728efb7693f1244e21293ff8d46f51a4b856326806a0837993",
            "ui-modal-open" to "f2986f65d8776deb4ceb3a9dbb5315e3c05ebe46b02b7abbccce11e852581305",
            "ui-modal-close" to "522f65f105e2895937eb6665ed4069bab3b6fbd9fd45b9238e61818a16d2f214",
            "ui-match-start" to "65270225cb990396f98a6bacd551c02b0f2a72621b7611a26c044fac92d19094",
            "ui-match-victory" to "faef61c2c2c663c74ecd77206df42946ed7de5be7826722c4ccad8cc75f9315c",
            "ui-match-defeat" to "0d8b067ea3a74316756cabc902857eb0e2e37db2249151580d9ae72c160f28a7")
        fun soundId(name: String) = ResourceId.parse("reforge:sounds/$name")
        fun eventId(name: String) = ResourceId.parse("reforge:events/$name")
        // These owned placeholders can be replaced by independently qualified private recordings.
        val aliases = mapOf("hover-fire" to "heavy-plasma-fire", "amphibious-lightning-fire" to "lightning-burst",
            "spider-lightning-fire" to "lightning-burst", "scout-plasma-fire" to "plasma-fire",
            "spider-gun-fire" to "autocannon-fire", "nuke-intercept" to "building-explode",
            "bomber-impact" to "naval-missile-fire")
        require(declarations.sounds.keys == expected.keys.map(::soundId).toSet() &&
            declarations.events.keys == (expected.keys + aliases.keys).map(::eventId).toSet()) {
            "PREPARE_FAILED: bundled sound event or resource declarations differ"
        }
        for ((event, sound) in aliases) require(declarations.events.getValue(eventId(event)).sound == soundId(sound)) {
            "PREPARE_FAILED: bundled sound alias $event differs"
        }
        val decoded = expected.mapValues { (name, hash) ->
            require(declarations.sounds.getValue(soundId(name)).file == "$name.wav" &&
                declarations.events.getValue(eventId(name)).sound == soundId(name))
            val input = resource("$name.wav")
            require(visualHash(input) == hash) { "PREPARE_FAILED: bundled $name sound identity changed" }
            val pcm = PcmAudioDecoder.decode(input, "bundled/$name.wav")
            pcm to pcm.wavBytes()
        }
        val sources = expected.entries.joinToString(",") { (name, hash) ->
            "{\"resource\":\"sounds/$name.wav\",\"sha256\":\"$hash\"}"
        }
        val outputs = decoded.entries.mapIndexed { index, (_, value) ->
            val (pcm, bytes) = value
            "\"sound$index\":{\"kind\":\"pcm16\",\"file\":\"sounds/$index.wav\"," +
                "\"channels\":${pcm.channels},\"sampleRate\":${pcm.sampleRate},\"frames\":${pcm.frames},\"sha256\":\"${visualHash(bytes)}\"}"
        }.joinToString(",")
        val profile = VisualAssetProfile.parse(("{\"schemaVersion\":1,\"profileId\":\"owned-base-sounds-v2\"," +
            "\"identity\":{\"manifestSha256\":\"${visualHash(metadata)}\"}," +
            "\"sources\":[{\"resource\":\"sounds/sounds.json\",\"sha256\":\"${visualHash(metadata)}\"},$sources]," +
            "\"unitOutputs\":{},\"terrainOutputs\":{},\"soundOutputs\":{$outputs}}").toByteArray())
        val publisher = VisualAssetCache(cacheRoot.toAbsolutePath().normalize().resolve("base-sounds").resolve(profile.key), profile)
        val fixed = publisher.locked { publisher.prepare {
            Files.createDirectory(it.resolve("sounds"))
            decoded.values.forEachIndexed { index, (_, bytes) -> Files.write(it.resolve("sounds/$index.wav"), bytes, CREATE_NEW) }
        } }
        val sounds = decoded.entries.mapIndexed { index, (name, value) ->
            val (pcm, bytes) = value
            soundId(name) to PreparedResourceSound(fixed.outputs.getValue("sound$index"), pcm.channels,
                pcm.sampleRate, pcm.frames, bytes.size, visualHash(bytes))
        }.toMap()
        return PcPreparedBaseSounds(sounds, declarations.events, fixed)
    }
}
