package com.rustedwarfare.reforge.client.assets

import com.rustedwarfare.reforge.client.ReforgeVersion
import org.hjson.JsonArray
import org.hjson.JsonObject
import org.hjson.JsonValue
import java.io.FileOutputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

/** Menu-thread ownership. Never interpret a path from an interrupted run as a load request. */
internal class ModLoadJournal(private val directory: Path) {
    data class Item(val id: String, val title: String, val path: String)
    data class Interrupted(val items: List<Item>)

    private val marker = directory.resolve("mod-load.journal")
    private var writing = false

    fun begin(items: List<Item>) {
        if (items.isEmpty()) return
        val list = JsonArray()
        for (item in items) list.add(JsonObject().add("id", item.id).add("title", item.title).add("path", item.path))
        val json = JsonObject().add("version", ReforgeVersion.DISPLAY_VERSION)
            .add("timestamp", System.currentTimeMillis()).add("packs", list)
        Files.createDirectories(directory)
        val tmp = Files.createTempFile(directory, "mod-load-", ".tmp")
        try {
            FileOutputStream(tmp.toFile()).use { stream ->
                stream.write(json.toString().toByteArray(Charsets.UTF_8))
                stream.fd.sync()
            }
            try {
                Files.move(tmp, marker, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(tmp, marker, StandardCopyOption.REPLACE_EXISTING)
            }
            writing = true
        } finally {
            Files.deleteIfExists(tmp)
        }
    }

    fun finish() {
        if (writing) {
            Files.deleteIfExists(marker)
            writing = false
        }
    }

    fun consume(): Interrupted? {
        if (Files.notExists(marker)) return null
        val items = try {
            require(Files.size(marker) <= 4L * 1024 * 1024)
            val json = JsonValue.readJSON(String(Files.readAllBytes(marker), Charsets.UTF_8)).asObject()
            json.get("packs").asArray().map { entry ->
                val pack = entry.asObject()
                Item(pack.get("id").asString(), pack.get("title").asString(), pack.get("path").asString())
            }
        } catch (_: Exception) {
            emptyList()
        }
        // A damaged marker still suppresses automatic mounting. A read-only directory stays safe.
        writing = true
        return Interrupted(items)
    }
}
