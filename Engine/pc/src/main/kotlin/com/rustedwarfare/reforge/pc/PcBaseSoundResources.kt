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
            "tank-fire" to "0ec2d4fa481b8c6f24769a0fe11b276cfb82f9ac842d9e5d471926101db7dae2",
            "naval-main-fire" to "e4e2740c24afcfc46dd0a1f6f922cc9f5a0339285898795cbabb694441c4ac07",
            "naval-missile-fire" to "57adb09337bf309c5bbb044495f369dfa750022f383f56a4d95a6039b1d4fa24",
            "nuke-launch" to "cc4a31bfb8504bbb4c2b58d44fba59c9f69821784ec26b9c5be294eb4d17c9a6",
            "nuke-explode" to "c85ec199148fc6216044591567b89f688298c81067b148091aab72fdcef12ca7",
            "cannon-fire" to "32fc8889180a865936ebc7c2a94a8162556d04f87b3b26b83ca871598dc464a6",
            "gun-fire" to "cafc525b636b5b43837c7d5ab09229e583d0d922599c67f8b228692752dc1e62",
            "autocannon-fire" to "f85ede3589dfbf9f2e6fc82273aa9544e6f3b3585bbec14381427a0dd1bc091d",
            "heavy-autocannon-fire" to "4cd8c8f3517d6f4f8e22d768b6174cef8e75c6b8b709dddd50f74ceabe08eb3d",
            "flak-cannon-fire" to "638ea5a181bd51eff74f7f563f48d1f4f7f5ee81ad9c080d33fd1379585e215c",
            "missile-hit" to "cd32a463fad2ebe04b0bb421ebbfe67ff1f99f7c2986b852701363706cf06e43",
            "plasma-fire" to "db14eb5a99c5cdd02c02a803d35e087e6905694a0f4b9a1aa94bb26fa4201890",
            "heavy-plasma-fire" to "2dd27c7e21afc3ed144f859267d1a023d27bd5ecc334440593722a088709a42b",
            "lightning-burst" to "5df7e3e74723b88f4a24e9cf5b8fe30b48aa6819ef6f226408269e984f01508d",
            "laser-deflect-charge" to "46b1410ea453eaebbda5aa004373e64cb05cc6df0bda72abcae5375ff237c103",
            "point-defense-intercept" to "dd26bb49f6c58296b32167f20eb8d0649c77ccbbeb8128a819455618efdaf495",
            "unit-explode" to "08fadde3ad93a920b0cfe5b7d6ca907fe5323a1d0b4f4f9ee75d29da18bb7232",
            "unit-explode-small" to "028be9e5a40893da66a8687582c38fe92f2b200acb9f4d4411789660af492eeb",
            "building-explode" to "1a6d975044e9c2a3c52fc9c1ba336b0a587e78b9a0295d710d4ad008deac0d1e",
            "bug-die" to "fe7a9d02c29fc64d4dfbc0556e29180eb6c8f027e8fc99807a123b8553b7f62f",
            "bug-attack" to "0a2c597b32a11b57adf649c602e12c4900a394ed2cd687d182269cef1fa656f2",
            "order-move" to "4aa7bfa907364dc9be2b48e87c7d59675a3875ec6af1a407de4cff7d25f78e36",
            "order-attack" to "10475dd9c7d81b12432edff72b4578e5894758202344da2f51fe65b302031837",
            "order-attack-alt" to "ea1c16c1e60e8dd1d6727511b4b66b38fa0f24f7c3c98b3b2e70ad2f96c7d32b",
            "ui-click" to "943daf80878c7bf6daf80b14a6c3a50ac4141552edda6929084b131c41836eb8",
            "ui-queue-add" to "fd55f3b3f012974b6ccc603c860e161fde376a89a0bbf111324169bca397e798",
            "ui-queue-remove" to "16a4863023e1cc22002c90290b44123bb572dbe62f3c4bc01d474acbac371390",
            "ui-error" to "19dcc612b0664fcfac51217ae52e398e19508e7222df5af55637c03506812f80",
            "alert-warning" to "0798a6918363bfc9375a0ece44dfa165eda8566217f931717aada11b2507896d",
            "ui-message" to "cd9d9fe8017c329530f4530175ff5f4da4448906d63e782a1e29dfed27e29ee9",
            "ui-tab-switch" to "ba8e64803979f3728efb7693f1244e21293ff8d46f51a4b856326806a0837993",
            "ui-modal-open" to "de8ec740cedc160b63a8982694eb8f69f29a3bb9209ca02417da8ffd634725fb",
            "ui-modal-close" to "d8b955ba3a7c6ece6b4d05cc4c362c75e68ac03e062d73567f90196cc9aa0c9d",
            "ui-match-start" to "65270225cb990396f98a6bacd551c02b0f2a72621b7611a26c044fac92d19094",
            "ui-match-victory" to "d297f781ab1f824a7f629491017477954747581321090e468f2c2c0c846e3c25",
            "ui-match-defeat" to "34ac7f5caa1d21f65ff27dd930e89a8f6ab863bb07fce85be6011a6b5aa269be")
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
