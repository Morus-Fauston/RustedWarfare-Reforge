package com.rustedwarfare.reforge.android

import android.content.Intent
import java.nio.file.Files
import java.nio.file.Path

internal class BenchmarkRun(val id: String, val scene: String, val fps: Int, val seed: Long, val steps: Int) {
    init {
        require(id.matches(Regex("[a-f0-9]{32}")))
        require(scene == "public" || scene == "shore")
        require(fps in listOf(0, 30, 60, 120) && steps in 1200..60000 && seed in 0..2147483647L)
    }

    fun publish(root: Path, bundle: Path?) {
        Files.createDirectories(root)
        val receipt = root.resolve("$id.json")
        require(!Files.exists(receipt))
        if (bundle != null) Files.copy(bundle, root.resolve("$id.zip"))
        val temp = Files.createTempFile(root, "pending-", ".tmp")
        try {
            Files.write(temp, """{"runId":"$id","ok":${bundle != null}}""".toByteArray())
            Files.move(temp, receipt)
        } finally {
            Files.deleteIfExists(temp)
        }
    }

    companion object {
        fun parse(input: Intent, app: String): BenchmarkRun? {
            // The normal exported launcher must never accept an automation command.
            if (input.component?.className != "$app.Benchmark" || input.action != "$app.BENCHMARK") return null
            return runCatching {
                BenchmarkRun(input.getStringExtra("runId").orEmpty(), input.getStringExtra("scene").orEmpty(),
                    input.getIntExtra("fps", -1), input.getLongExtra("seed", -1), input.getIntExtra("steps", -1))
            }.getOrNull()
        }
    }
}
