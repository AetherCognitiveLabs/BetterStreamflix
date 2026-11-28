package com.betterstreamflix.app.providers

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.BeforeClass
import org.junit.Test
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/**
 * Live smoke test: hits every registered provider's home + catalog + search
 * endpoints and writes a pass/fail report. Not a correctness test — it exists to
 * surface dead domains / parse crashes across the whole registry.
 *
 * Run: ./gradlew :app:testDebugUnitTest --tests "*ProviderLiveSmokeTest*"
 * Report: app/build/provider-smoke-report.txt + stdout.
 */
class ProviderLiveSmokeTest {

    private data class Probe(
        val name: String,
        val status: String, // PASS | EMPTY | FAIL | SKIP | TIMEOUT
        val detail: String,
    )

    companion object {
        @JvmStatic
        @BeforeClass
        fun stubAndroidSingletons() = JvmAndroidStubs.install()

        private const val HOME_MS = 30_000L
        private const val CATALOG_MS = 20_000L
        private const val SEARCH_MS = 20_000L
    }

    @Test
    fun smokeAllProviders() = runBlocking {
        // Optional subset: -PproviderSmokeFilter=vavoo (or PROVIDER_SMOKE_FILTER env)
        val filter = (System.getProperty("provider.smoke.filter") ?: System.getenv("PROVIDER_SMOKE_FILTER"))
            ?.lowercase()?.takeIf { it.isNotBlank() }
        val providers = Provider.providers.keys
            .filter { filter == null || it.name.lowercase().contains(filter) }
            .toList()
        println("ProviderLiveSmoke: probing ${providers.size} providers (filter=${filter ?: "none"})")

        val results = java.util.concurrent.ConcurrentLinkedQueue<Probe>()
        val done = AtomicInteger(0)
        val semaphore = kotlinx.coroutines.sync.Semaphore(8)

        providers.map { provider ->
            async(Dispatchers.IO) {
                semaphore.acquire()
                try {
                    results += probe(provider)
                } catch (t: Throwable) {
                    results += Probe(provider.name, "FAIL", t.javaClass.simpleName + ": " + t.message)
                } finally {
                    semaphore.release()
                    val n = done.incrementAndGet()
                    if (n % 10 == 0) println("ProviderLiveSmoke: $n/${providers.size}")
                }
            }
        }.awaitAll()

        val sorted = results.sortedBy { it.name }
        val report = buildString {
            appendLine("# Provider smoke report ${java.time.Instant.now()}")
            appendLine("# total=${sorted.size}")
            sorted.groupBy { it.status }.forEach { (k, v) -> appendLine("# $k=${v.size}") }
            appendLine()
            sorted.forEach { appendLine("${it.status.padEnd(7)} | ${it.name.padEnd(28)} | ${it.detail.take(160)}") }
        }

        val out = File("build/provider-smoke-report.txt")
        out.parentFile?.mkdirs()
        out.writeText(report)
        println(report)

        val failures = sorted.count { it.status == "FAIL" || it.status == "TIMEOUT" }
        println("ProviderLiveSmoke DONE: ${sorted.size} providers, $failures failures -> ${out.absolutePath}")
    }

    private suspend fun probe(provider: Provider): Probe {
        val name = provider.name
        if (ProviderHealth.isQuarantined(provider)) {
            return Probe(name, "SKIP", "quarantined")
        }

        // 1) Home — provider exceptions propagate to the caller's catch (FAIL);
        // only a real timeout returns null here.
        val cats = withTimeoutOrNull(HOME_MS) { provider.getHome() }
            ?: return Probe(name, "TIMEOUT", "getHome >${HOME_MS}ms")
        val items = cats.sumOf { it.list.size }
        if (cats.isEmpty()) return Probe(name, "EMPTY", "home returned no categories")

        // 2) Catalog probe (movies or tv depending on support)
        val support = Provider.providers[provider]
        val catalogDetail = when {
            support?.movies == true -> probeList("movies") { provider.getMovies(1) }
            support?.tvShows == true -> probeList("tvShows") { provider.getTvShows(1) }
            else -> "no-catalog-support"
        }
        if (catalogDetail.startsWith("FAIL") || catalogDetail.startsWith("TIMEOUT")) {
            return Probe(name, catalogDetail.substringBefore(':').let { if (it == "TIMEOUT") "TIMEOUT" else "FAIL" }, "home ok (${items} items); catalog: $catalogDetail")
        }

        // 3) Search probe
        val searchDetail = probeSearch(provider)
        if (searchDetail.startsWith("FAIL") || searchDetail.startsWith("TIMEOUT")) {
            return Probe(name, if (searchDetail.startsWith("TIMEOUT")) "TIMEOUT" else "FAIL",
                "home ok (${items} items); catalog ok; search: $searchDetail")
        }

        val status = if (items == 0) "EMPTY" else "PASS"
        return Probe(name, status, "home=$items items/${cats.size} cats; catalog=$catalogDetail; search=$searchDetail")
    }

    private suspend fun probeList(kind: String, call: suspend () -> List<*>): String =
        withTimeoutOrNull(CATALOG_MS) {
            runCatching { call() }
                .fold(
                    onSuccess = { list -> "${list.size} items" },
                    onFailure = { e -> "FAIL:${e.javaClass.simpleName}:${e.message}" },
                )
        } ?: "TIMEOUT"

    private suspend fun probeSearch(provider: Provider): String =
        withTimeoutOrNull(SEARCH_MS) {
            runCatching { provider.search("avatar", 1) }
                .fold(
                    onSuccess = { list -> "${list.size} hits" },
                    onFailure = { e -> "FAIL:${e.javaClass.simpleName}:${e.message}" },
                )
        } ?: "TIMEOUT"
}
