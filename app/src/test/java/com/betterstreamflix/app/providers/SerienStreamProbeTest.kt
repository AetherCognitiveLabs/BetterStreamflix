package com.betterstreamflix.app.providers

import kotlinx.coroutines.runBlocking
import org.junit.BeforeClass
import org.junit.Test

/** One-off diagnostic: why does SerienStream.getHome() return no categories on JVM? */
class SerienStreamProbeTest {

    companion object {
        @JvmStatic
        @BeforeClass
        fun stubAndroidSingletons() = JvmAndroidStubs.install()
    }

    @Test
    fun probe() {
        runBlocking {
        println("candidateDomains=${SerienStreamProvider.candidateDomains()}")
        for (domain in SerienStreamProvider.candidateDomains()) {
            val scheme = if (domain == "186.2.175.5") "http" else "https"
            val base = "$scheme://$domain/"
            try {
                val svc = SerienStreamProvider.SerienStreamService.build(base)
                val doc = svc.getHome()
                val html = doc.html()
                println("DOMAIN $domain -> len=${html.length} " +
                    "heroSlide=${Regex("home-hero-slide").findAll(html).count()} " +
                    "trend=${Regex("trend-card").findAll(html).count()} " +
                    "serieLinks=${Regex("/serie/").findAll(html).count()} " +
                    "title=${doc.title().take(60)}")
            } catch (e: Exception) {
                var c: Throwable? = e
                var d = 0
                val chain = mutableListOf<String>()
                while (c != null && d < 4) {
                    chain += "${c.javaClass.simpleName}:${c.message?.take(80)}"
                    c = c.cause
                    d++
                }
                println("DOMAIN $domain -> FAIL ${chain.joinToString(" <- ")}")
            }
        }
        val t = runCatching { SerienStreamProvider.getHome() }
        t.onSuccess { cats ->
            println("getHome OK: ${cats.size} cats, items=${cats.sumOf { it.list.size }}")
            cats.take(3).forEach { println("  cat '${it.name}': ${it.list.size}") }
        }
        t.onFailure { e ->
            var c: Throwable? = e
            var d = 0
            while (c != null && d < 6) {
                println("CAUSE[$d] ${c.javaClass.name}: ${c.message}")
                c = c.cause
                d++
            }
        }
        }
    }
}
