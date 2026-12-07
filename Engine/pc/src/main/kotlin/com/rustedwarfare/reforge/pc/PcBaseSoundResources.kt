package com.rustedwarfare.reforge.pc

import com.rustedwarfare.reforge.client.PreparedResourceSound
import com.rustedwarfare.reforge.client.ResourceId
import com.rustedwarfare.reforge.client.ResourceSoundEvent
import com.rustedwarfare.reforge.client.ResourceSoundManifest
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
            "tank-fire" to "718d7b5b936a73552caf39756c8a2dfa2765731c2fc4c25a073e87cb36ce6af0",
            "naval-main-fire" to "1d3c514114c920934e360b49cde5d3fdf68acce251c935dd467ed1a556b342eb",
            "naval-missile-fire" to "e525e90a3f8a374cd5dab5ada3505574da5b326c0a5c53c9a43a165d29fa6332",
            "nuke-launch" to "1c9ca58b4c7b01d29fa43eee380f9aae944b38b18efd9f8829f98e31c9654ee4",
            "nuke-explode" to "ab23c1376ddf7078f1ba06566db3632231d3d198ab05f289fd9374471d81e838",
            "cannon-fire" to "d2eadfabf79ca3d1b9d2129ca95504239714f29eb53eabd0336df17bed16b4aa",
            "gun-fire" to "c0937a4c483de078d0d54a3eabf32127bef06ebee7a3cb635d5d85fe5bb0c162",
            "autocannon-fire" to "49795ce96d23c5ca1ccd00a3240c8c6fe75f0e321a7405ce6aa943bbfcab1e24",
            "heavy-autocannon-fire" to "a8f330e13fd85f5e9eff0e9d996415011fc88d4086c4b68a60e284d9886ff89c",
            "flak-cannon-fire" to "47f47711a0a244138ee6eb5a160dbdebd969f00f4aee494bee661857289ab2b9",
            "missile-hit" to "0a3a830b177a482326895f0682478f457be7c73bbbeefe6a2de97de034bb4012",
            "plasma-fire" to "568f6595645ece7f67e11a46565f569e87a8dee6ee6cc7e28af2286f65076ffd",
            "heavy-plasma-fire" to "073b6870280137ab5d21444feeb08d135976d4370c814279a22cf22b670783af",
            "lightning-burst" to "59cd37d114b2326aa323e9b44c179ca6d06fb78a9aae4e44866c88930342c08f",
            "laser-deflect-charge" to "aefb3e6faf4e372786fb2ddc91fa02b4368d63e1d76d7444a7c4faab65618601",
            "point-defense-intercept" to "d7e62424d3b815fd5f571aa6c83ce5e9136caf31e312df7da499fae1bb8c39e7",
            "unit-explode" to "c21a75ddf38f4cd47c3df19259493890b9bea9d27450c7bcc8658c5b44bfa253",
            "unit-explode-small" to "af4e4a8a2ce0637bddfc76e1f1875c9c49b77f71fbedc33dd22d95a72179062a",
            "building-explode" to "a0cb39b5bc13566e9cacc99114dbbff0c3bb056ce16f9494aee4b4f4d9c7f6cf",
            "bug-die" to "aee11ff9519f148b387a36d5439ad7508a458bb86328d24fe80b0b72eac1ccf3",
            "bug-attack" to "bcc864bb27abcbd8dc3c45d29266d625cb7db23237435c0e494eacf5e107ad0a",
            "order-move" to "4ce1f90b3e18cc59b762fa701e43016404d323945e00c9b54aa41108eaadc8ee",
            "order-attack" to "d482e6770ddbd003824a262f3330395d1eef92097a142b7130a558121be20610",
            "order-attack-alt" to "f2531e5c52bf557c9ff98e82a48d2e70b109bd272df6c7575d6b2111f3fcae4f",
            "ui-click" to "4afdba2a13eb25569f01432b0b3380637e654a35e343b9215a28b030c6439d34",
            "ui-queue-add" to "a1c651bb5c6e542ca81a3b9d59e09ab7a561359ed4f4b136220c6e84db37b300",
            "ui-queue-remove" to "bb4e35db1ed88bbd8248b5c84f6b87e68292c34781fb2d1dad93c25556f773cc",
            "ui-error" to "17c38c142b57f9612b9d37ae3b5330d41a0652e41cf2d0f1c58845f910f31994",
            "alert-warning" to "6984067c32924c46b6c50d3a72aa1af4a80d1564ae0c48be2a13f123d8ab302f",
            "ui-message" to "351bd469ed12553d8715b989fa5f22f50ed0c40bfeefd061cdb5ee3a1fc57d1d",
            "ui-tab-switch" to "6afd06520fbdaccd65a35406a6b2770ae3b743b08ea9456b508a030a071e61be",
            "ui-modal-open" to "86201c8b0447af0685341fe87b86569e1f8e29e25df7ad2f65088434500dcc10",
            "ui-modal-close" to "d1517141f7889bf71303b9ed6e73c7ded48da957bfed29a3af12a81fba753a61",
            "ui-match-start" to "e8175554cfa225a780b12f138d280046469951922233d0d0dd769b9df99a2914",
            "ui-match-victory" to "272abf226d403b1a3fc14dc0a20dae2bf223aadfbc62f04a5556b560d09c5e42",
            "ui-match-defeat" to "6bdc7e2b123033c853a55f054f6b260eb0e5f765c46af6a174f794d7c549e56e")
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
