package com.betterstreamflix.app.providers

/**
 * Provider health / hygiene: quarantine chronically brittle sources and define
 * the smoke-test priority set for CI / manual checks.
 */
object ProviderHealth {

    /**
     * Providers hidden from the default picker until the user enables
     * "Show quarantined providers" in settings. Names must match [Provider.name].
     */
    val quarantinedNames: Set<String> = setOf(
        "Fanpelis",
        "Kidraz",
        "Einschalten",
        "Series Turcas",
        "FrenchManga",
        "MKissa",
        "FrenchAnime",
        "Doramasflix",
        // Domain dead as of 2026-10 (streamingita.homes is a parked page); keep entry for URL override.
        "StreamingIta",
        // anymovie.cc is a parked page (parklogic), not a catalog.
        "AnyMovie",
        // sflix.to accepts DNS but the HTTPS home times out and no live mirror answers.
        "SFlix",
        // Embedindia player is JS/ad-gated with no plaintext m3u8; catalog still loads via PPV API.
        "SportsBite",
        // burningseries.co serves a parked page (162.4.84.x sinkhole); bs.to has no A record.
        "BurningSeries",
        // animebum.net DNS maps to 127.0.0.1 — sabotaged/self-parked zone.
        "AnimeBum",
        // streamsports99.su resolves but the host never answers.
        "StreamSports99",
        // librefutbol2.com / tvporinternet.org resolve to the same dead host (23.152.40.244).
        "Tv Libre Futbol",
        "TvPorInternet2",
        // animeflv.vc returns 410 — the site was shut down (MPA/ACE action, mid-2026);
        // remaining "AnimeFLV" domains are unlicensed clones. JKAnime covers the niche.
        "AnimeFLV",
        // flixium.top serves a 502 / nginx placeholder; no live mirror found (2026-11).
        "Flixium",
        // cinehax.com backend (custom WP REST + /watch/ pages) is gone; clones like
        // cinehax.net are a different gnulahd SPA needing a full API rewrite.
        "CineHax",
        // otakufr.cc dead; otakufr.org is a JS SPA without the old server-rendered
        // markup (article.card/en-cours) — needs an API rewrite.
        "Otakufr",
        // guarda-serie.ovh redirect-loops; no working mirror found (2026-11).
        "GuardaSerie",
    )

    /**
     * Config-URL providers that should surface an "Update domain" CTA when
     * quarantined or when the home circuit is open. Includes DE mirrors that
     * commonly hop domains (KellerKino, KinoGer).
     */
    val domainUpdateAllowlist: Set<String> = setOf(
        "Kellerkino",
        "KinoGer",
        "SerienStream",
        "HDFilme",
        "MEGAKino",
        "Filmpalast",
        // StreamingIta / AnyMovie / SFlix defaults are parked/dead — hide auto CTA;
        // users can still set PROVIDER_URL manually.
        "CineHax",
        "Wiflix",
        "Frembed",
    )

    /** Known-dead defaults that must not get an auto "Update domain" CTA. */
    val parkedDefaultNames: Set<String> = setOf(
        "StreamingIta",
        "AnyMovie",
        "SFlix",
        "BurningSeries",
        "AnimeBum",
        "StreamSports99",
        "Tv Libre Futbol",
        "TvPorInternet2",
    )

    fun supportsDomainUpdate(provider: Provider): Boolean =
        provider is ProviderConfigUrl &&
            !parkedDefaultNames.contains(provider.name) &&
            (domainUpdateAllowlist.contains(provider.name) || isQuarantined(provider))

    /** High-traffic providers that smoke harnesses should prioritize. */
    val topSmokeNames: List<String> = listOf(
        "SerienStream",
        "StreamingCommunity",
        "StreamingCommunity (EN)",
        "GuardaFlix",
        "GuardaSerie",
        "Eurostreaming",
        "Altadefinizione",
        "HDFilme",
        "Frembed",
        "AniWorld",
        // SFlix / AnyMovie quarantined parked defaults — omit from smoke priority.
        "Cine24h",
        "SoloLatino",
        "MEGAKino",
        "Filmpalast",
        "KinoGer",
        "HiAnime",
        "DaddyLive TV",
        "MAGISTV",
        "CableVisionHD",
        // StreamSports99 quarantined (dead host) — omit from smoke priority.
    )

    fun isQuarantined(provider: Provider): Boolean =
        quarantinedNames.contains(provider.name)

    fun isQuarantinedName(name: String): Boolean =
        quarantinedNames.contains(name)

    fun activeProviders(includeQuarantined: Boolean): List<Provider> {
        return Provider.providers.keys.filter { provider ->
            includeQuarantined || !isQuarantined(provider)
        }
    }

    fun smokeTargets(includeQuarantined: Boolean = false): List<Provider> {
        val active = activeProviders(includeQuarantined).associateBy { it.name }
        return topSmokeNames.mapNotNull { active[it] }
    }

    /**
     * Sort key for the provider picker: recently healthy homes rise, open circuits sink.
     * Lower is better.
     */
    fun pickerRank(providerName: String): Int {
        if (isQuarantinedName(providerName)) return 1_000
        if (ProviderSmoke.isHomeCircuitOpen(providerName)) return 500
        val failures = ProviderSmoke.failureCount(providerName)
        return failures.coerceAtMost(50)
    }

    /**
     * Display helper — top hosters this profile has learned as stable for [providerName]
     * via [ProviderServerAb] (Provider A/B). Empty when there is not enough signal yet.
     */
    fun learnedStableServers(providerName: String, limit: Int = 3): List<String> =
        ProviderServerAb.topServers(providerName, limit = limit).map { (key, _) ->
            key.replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() }
        }
}
