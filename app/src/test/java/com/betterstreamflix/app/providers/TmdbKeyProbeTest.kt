package com.betterstreamflix.app.providers

import com.betterstreamflix.app.utils.TMDb3
import kotlinx.coroutines.runBlocking
import org.junit.BeforeClass
import org.junit.Test

/** One-off diagnostic: prints the full causal chain behind TMDb failures on JVM. */
class TmdbKeyProbeTest {

    companion object {
        @JvmStatic
        @BeforeClass
        fun stubAndroidSingletons() = JvmAndroidStubs.install()
    }

    @Test
    fun probe() = runBlocking {
        println("effectiveApiKey='${TMDb3.effectiveApiKey()}' hasApiKey=${TMDb3.hasApiKey()}")
        val t = runCatching { TmdbProvider("en").getHome() }
            .exceptionOrNull()
        if (t == null) {
            println("TmdbProvider.getHome OK")
        } else {
            var e: Throwable? = t
            var depth = 0
            while (e != null && depth < 8) {
                println("CAUSE[$depth] ${e.javaClass.name}: ${e.message}")
                e = e.cause
                depth++
            }
        }
    }
}
