package com.betterstreamflix.app.utils

import com.betterstreamflix.app.BetterStreamflixApp
import java.io.File

/**
 * App-cache directory for OkHttp [okhttp3.Cache] instances.
 *
 * Providers build their HTTP caches eagerly at class-init; on a plain JVM
 * (unit tests) [BetterStreamflixApp.instance] is not initialized yet, so fall
 * back to the temp dir instead of crashing <clinit>. On device the real
 * cacheDir is always available.
 */
object HttpCacheDirs {
    fun dir(name: String): File =
        runCatching { File(BetterStreamflixApp.instance.cacheDir, name) }
            .getOrElse {
                File(System.getProperty("java.io.tmpdir"), "bsfs-cache-$name")
                    .apply { mkdirs() }
            }
}
