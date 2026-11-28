package com.betterstreamflix.app.providers

import org.junit.BeforeClass
import org.junit.Test
import java.io.File

/**
 * Loads every provider class registered in [Provider.providers] (parsed from
 * Provider.kt source) and reports which ones crash during <clinit> on a plain
 * JVM — i.e. which ones eagerly touch Android singletons (BetterStreamflixApp,
 * UserPreferences prefs, CookieManager) at class-init time.
 *
 * Run: ./gradlew :app:testDebugUnitTest --tests "*ProviderInitProbeTest*"
 */
class ProviderInitProbeTest {

    companion object {
        @JvmStatic
        @BeforeClass
        fun installStubs() = JvmAndroidStubs.install()
    }

    @Test
    fun probeProviderClassInit() {
        val source = locateProviderSource()
            ?: error("Provider.kt not found from ${File("").absolutePath}")
        val text = source.readText()

        // Entries look like: `FooProvider to ProviderSupport(...)`,
        // `StreamingCommunityProvider("it") to ...`, `CfGenericProvider(`,
        // `com.betterstreamflix.app.platform.jellyfin.JellyfinProvider to ...`
        val names = linkedSetOf<String>()
        Regex("""([\w.]+?Provider)\s*(?:\([^)]*\))?\s+to\s+ProviderSupport""")
            .findAll(text)
            .forEach { m -> names += m.groupValues[1] }
        // Constructor-style entries without `to` on same line are covered above;
        // also catch qualified platform providers explicitly.
        Regex("""(com\.betterstreamflix\.app\.[\w.]+?Provider)\s+to\s+ProviderSupport""")
            .findAll(text)
            .forEach { m -> names += m.groupValues[1] }

        println("ProviderInitProbe: ${names.size} provider classes")

        val failures = mutableListOf<String>()
        names.sorted().forEach { raw ->
            val fqn = if ('.' in raw && raw.startsWith("com.")) raw
                else "com.betterstreamflix.app.providers.$raw"
            val result = runCatching {
                Class.forName(fqn, true, javaClass.classLoader)
            }
            result.onFailure { t ->
                val cause = generateSequence(t) { it.cause }.last()
                failures += "$fqn -> ${cause.javaClass.simpleName}: ${cause.message}"
            }
        }

        println("ProviderInitProbe: ${names.size - failures.size} OK, ${failures.size} clinit failures")
        failures.forEach { println("  FAIL $it") }
    }

    private fun locateProviderSource(): File? {
        val candidates = listOf(
            "src/main/java/com/betterstreamflix/app/providers/Provider.kt",
            "../BetterStreamflix/app/src/main/java/com/betterstreamflix/app/providers/Provider.kt",
            "app/src/main/java/com/betterstreamflix/app/providers/Provider.kt",
            "C:/BetterStreamflix/BetterStreamflix/app/src/main/java/com/betterstreamflix/app/providers/Provider.kt",
        )
        return candidates.map(::File).firstOrNull { it.isFile }
    }
}
