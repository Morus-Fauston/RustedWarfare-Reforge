package com.rustedwarfare.reforge.pc

import com.rustedwarfare.reforge.client.outgame.PackSettingsController
import java.nio.file.Path

/** Callers check individual maps or the game JAR before running optional capture tracks. */
internal fun steamOriginalTestRoot(): Path =
    sequenceOf("RWRE_STEAM_ORIGINAL", "RWRE_SEA_ORIGINAL")
        .mapNotNull { System.getenv(it)?.trim()?.takeIf(String::isNotEmpty) }
        .firstOrNull()?.let { Path.of(it).toAbsolutePath().normalize() }
        ?: PackSettingsController.discoverLocalSteamRustedWarfareDir()
        ?: Path.of(System.getProperty("user.home"), ".local/share/Steam/steamapps/common/Rusted Warfare")
