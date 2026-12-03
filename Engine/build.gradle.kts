import java.lang.management.ManagementFactory
import org.gradle.api.services.BuildService
import org.gradle.api.services.BuildServiceParameters
import org.gradle.api.tasks.testing.Test

plugins {
    kotlin("jvm") version "2.3.20" apply false
    id("com.android.application") version "9.1.1" apply false
}

group = "com.rustedwarfare.reforge"
version = "0.1.0-SNAPSHOT"

/**
 * Shared low-memory Gradle BuildService capping concurrent `Test` tasks across subprojects
 * when developers run `./gradlew test` directly on 12-16 GiB machines (`ENG-P024-010`).
 * Controlled via `REFORGE_HOST_MEMORY_GIB` or `-Dreforge.host.memory.gib=<GiB>`.
 */
abstract class LowMemoryTestGateService : BuildService<BuildServiceParameters.None>

val detectedHostMemoryGiB: Double? = run {
    val override = providers.systemProperty("reforge.host.memory.gib").orNull
        ?: providers.environmentVariable("REFORGE_HOST_MEMORY_GIB").orNull
    override?.toDoubleOrNull()?.takeIf { it.isFinite() && it > 0.0 }
        ?: (ManagementFactory.getOperatingSystemMXBean()
            as? com.sun.management.OperatingSystemMXBean)
            ?.totalMemorySize
            ?.takeIf { it > 0L }
            ?.let { it / (1024.0 * 1024.0 * 1024.0) }
}

val maxConcurrentTestTasks: Int? = when {
    detectedHostMemoryGiB != null && detectedHostMemoryGiB <= 18.0 -> 1
    detectedHostMemoryGiB != null && detectedHostMemoryGiB < 28.0 -> 2
    else -> null
}

if (maxConcurrentTestTasks != null) {
    val lowMemoryTestGate = gradle.sharedServices.registerIfAbsent(
        "engineLowMemoryTestGate",
        LowMemoryTestGateService::class.java,
    ) {
        maxParallelUsages.set(maxConcurrentTestTasks)
    }
    subprojects {
        tasks.withType<Test>().configureEach {
            usesService(lowMemoryTestGate)
        }
    }
}
