package com.rustedwarfare.reforge.client

import com.rustedwarfare.reforge.client.assets.UiStrings
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

private val separators = Regex("[\\p{C}\\p{Z}\\s]+")
private val localPath = Regex("""(?:[A-Za-z]:[\\/]|\\\\|(?:^|\s)/\S|[\\/]\S+[\\/])""")

internal fun cleanHardwareText(raw: String): String {
    val value = raw.replace(separators, " ").trim()
    if (value.isEmpty() || localPath.containsMatchIn(value)) return "Unknown"
    return value.take(96).trimEnd().dropLastWhile { it.isHighSurrogate() }
}

internal fun desktopEnvironment(): BootstrapScreen.Environment {
    val arch = System.getProperty("os.arch", "unknown")
    val os = System.getProperty("os.name", "Desktop")
    val version = System.getProperty("os.version", "")
    val processor = System.getenv("PROCESSOR_IDENTIFIER")?.takeIf { it.isNotBlank() }
        ?: "$arch (" + Runtime.getRuntime().availableProcessors() + " cores)"
    return BootstrapScreen.Environment("$os $version ($arch)", "Desktop PC", processor)
}

internal object DiagnosticNames {
    private val format = DateTimeFormatter.ofPattern("uuuu.MM.dd HH.mm.ss", Locale.ROOT)
        .withResolverStyle(java.time.format.ResolverStyle.STRICT)
    private val unsafe = Regex("[^A-Za-z0-9 _()+.-]+|[.]{2,}")
    private val pattern = Regex("""[0-9]{1,6}\.[0-9]{1,6}\.[0-9]{1,6} ([A-Za-z0-9 _()+.-]{1,48}) ([0-9.]{10} [0-9.]{8})\.zip""")

    private fun segment(model: String): String = model.replace(unsafe, " ").replace(separators, " ")
        .take(48).trim(' ', '.').ifBlank { "Device" }

    fun matches(name: String): Boolean {
        val match = pattern.matchEntire(name) ?: return false
        val (model, timestamp) = match.destructured
        return segment(model) == model && runCatching { LocalDateTime.parse(timestamp, format) }.isSuccess
    }

    fun file(model: String, time: LocalDateTime): String =
        ReforgeVersion.DISPLAY_VERSION.removePrefix("v") + " " + segment(model) + " " + format.format(time) + ".zip"
}

internal fun BootstrapScreen.Environment.bundleName(time: LocalDateTime = LocalDateTime.now()): String =
    DiagnosticNames.file(deviceModel, time)

internal fun BootstrapScreen.Environment.jsonFields(): String {
    fun escape(value: String) = value.replace("\\", "\\\\").replace("\"", "\\\"")
    return """"osVersion":"${escape(osVersion)}","deviceModel":"${escape(deviceModel)}","socModel":"${escape(socModel)}""""
}

internal fun BootstrapScreen.Environment.rows() = listOf(
    UiStrings.get("hardware.system") to osVersion,
    UiStrings.get("hardware.device") to deviceModel,
    UiStrings.get("hardware.processor") to socModel,
)
