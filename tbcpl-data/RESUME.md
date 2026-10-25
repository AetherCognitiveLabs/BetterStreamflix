# TBCPL Provider Integration — Resume

## Scope
268 unique sites, 16 regions, from tbcpl-data/Region-Links/links.{REGION}.json
Already covered by BetterStreamflix: 24. Gap: 244.
Not implementable: 17 paid (DRM), 16 apps (APKs), 40 manga (needs reader subsystem).
Realistic video providers: ~171.

## Done (committed on main)
- ArdMediathekProvider  — ArdGatewayProvider(channel="ard")      ✅ committed
- SportschauProvider    — ArdGatewayProvider(channel="sportschau") ✅ committed
- ZdfMediathekProvider  — ZdfApiProvider(api.zdf.de)             ✅ committed
- DreisatProvider       — ZdfApiProvider(api.3sat.de)            ✅ committed
- StreamcloudProvider   — streamcloud.date DLE + devideosrc.co   ✅ committed

## StreamCloud notes (StreamcloudProvider.kt)
- Base: https://streamcloud.date — Datalife Engine (DLE), NO Cloudflare
- Lists: /filme-stream/page/N/, /serien/page/N/, /neue-filme/, /{genre}/page/N/
- Items: #dle-content .item → .thumb a[href] (detail /{id}-{slug}.html),
  .thumb[title], img[src], .f_year
- Search: GET /index.php?do=search&subaction=search&search_start=N&story=Q
- Detail: iframe src https://devideosrc.co/{movie|tv}/{imdbId} (+ YT trailer,
  /player/player.php = ads, ignore)
- Streams: fetch devideosrc embed page → token: "..." (+ type: 'movie')
  → POST https://devideosrc.co/api/embed-links {type,id,token}
  → sources[] {name,url} = standard hoster embeds (dropload, doodstream,
  mixdrop, voe, supervideo) → resolved by shared Extractor.extract()
- NOTE: TBCPL listed streamcloud.eu = PARKED domain; real site is
  streamcloud.date (WordPress-style DLE clone)

## DE batch — final status
- DONE: ARD, Sportschau, ZDF, 3sat, StreamCloud (5/10)
- DEFERRED: Netzkino (YouTube backend, see below)
- UNREACHABLE from dev environment (retest from another network):
  - StreamKiste: .taxi→.bid chain, .bid SSL cert invalid, all mirrors 000
  - Kinox/Kinoz: kinoz.to/kinox.to/kinox.am down; kinox.me = SCAM redirect
    chain (lands on fake tageschau.co article — do NOT use that mirror)
  - BurningSeries: burningseries.ac down, .co JS-challenge loop,
    .domains parked (parklogic)
  - VIPBox: vipbox.lc → vipbox.fm times out

## Verified API notes

### ARD page-gateway (ArdGatewayProvider.kt)
- Base: https://api.ardmediathek.de/page-gateway
- Home:    GET /pages/{channel}/home           → widgets[] → teasers[]
- Search:  GET /pages/{channel}/search?query=Q&vodPageSize=24&showPageSize=24&vodPageNumber=N&showPageNumber=N
           → vodResults[] (EPISODE/SINGLE), showResults[] (SEASON_SERIES/INFINITE_SERIES)
           Blank query = whole catalog (used for getMovies/getTvShows browse)
- Detail:  follow teaser.links.target.href (pages/{ch}/item/{id} or pages/{ch}/grouping/{id})
- Streams: doc → mediaCollection → streams[] → media[] → url (m3u8/mp4); subtitles[]
- Images:  images.{aspect16x9|aspect16x7}.src with {width} placeholder
- Skip coreAssetType == EVENT_LIVESTREAM (live providers cover those)
- Working channels: ard, sportschau, daserste (daserste not yet registered)
- Dead paths (404): pages/*/search-results, widgets/*/search, pages/*/suche,
  pages/*/rubric/*, pages/*/rubrics/*, pages/*/editorial, pages/*/compilations

### ZDF family (ZdfMediathekProvider.kt)
- Base: https://api.zdf.de | https://api.3sat.de
- Auth: header `Api-Auth: Bearer {token}` — token embedded in homepage HTML
  as `apiToken\":\"{token}\"`; provider scrapes it lazily on 401/403
  Fallback tokens: zdf ahBaeMeekaiy5ohsai4bee4ki6Oopoi5quailieb,
                   3sat 22918a9c7a733c027addbcc7d065d4349d375825
- Search:  GET /search/documents?q=Q&profile=default&itemCount=24&page=N
           → http://zdf.de/rels/search/results[] → http://zdf.de/rels/target
           target.contentType: episode|brand; target.canonical → doc id
           Blank q = whole catalog
- Detail:  GET /content/documents/{docId}.json?profile=default
           docId e.g. page-video-ard-tatort-100, page-index-*, collection-index-*
- Episodes: recursively walk brand doc JSON for contentType==episode / type==page-video
- Streams: doc → mainVideoContent.{rel}/target.streams.default.{rel}/streams/ptmd-template
           → GET /content/documents/vod-*.json?profile=tmd
           → priorityList[].formitaeten[] type h264_aac_ts_http_m3u8_http (HLS)
             | h264_aac_mp4_http_na_na (MP4) → qualities[].audio.tracks[].uri
- Captions: ptmd.captions[] (ebu-tt / TTML, lang field)

### Netzkino — DEFERRED (YouTube backend)
- API live: https://api.netzkino.de.simplecache.net/capi-2.0a/
- Index:    GET index.json?d=www → categories[] (id, slug, title, post_count)
- Category: GET categories/{id}.json?d=www&count=30&page=N → posts[] (49 pages for action)
- Search:   GET search?d=www&q=Q&count=N  (NO .json suffix!) → posts[]
- Posts: custom_fields.{Streaming=['Channel/Slug'], featured_img_all, IMDb-Bewertung,
          Jahr, FSK, Duration, ...}
- BLOCKER: custom_fields.Streaming is a YouTube channel/video-slug ref
  (e.g. Great_Movies_NK/Arizona_Kid), Youtube_Delivery_Id mostly empty.
  App has no YouTube stream extraction (only WebView/intent trailer playback).
  Revisit if a YouTube extractor/innertube resolver lands.

## Remaining DE batch
- StreamKiste  (scraper, streamkiste.tv / rotating domain — needs live probing)
- Kinox/Kinoz  (scraper, kinox.to family — rotating domains, CF possible)
- BurningSeries (scraper, bs.to — CF-protected, likely hard)
- streamcloud  (scraper, streamcloud.eu — dead? probe)
- VIPBox       (live sports embeds, vipbox.lc — embed resolver needed)

## Provider conventions (repo)
- object/class implementing Provider in app/providers/, registered in
  Provider.kt `providers` map with ProviderSupport(movies=, tvShows=,)
- NetworkClient.default.newCall(Request).execute().use{} for HTTP
- JSONObject parsing, defensive opt*/takeIf — never crash on malformed data
- Episode.tvShow + Season.tvShow back-refs must be set after building TvShow
- id strings must round-trip through detail/servers/video calls
- Commit style: short imperative English, no prefixes, human-looking
- Git identity: BetterStreamflix <333210020+BetterStreamflix@users.noreply.github.com>

## EN batch — status
- DONE: LookMovie2Provider (movies only) — committed
- DONE: OnlyflixProvider (movies+series) — committed
  - WordPress site, cards = article.of-media-card (a.of-media-card__link
    aria-label="Open {title}", data-of-lazy-poster / data-of-lazy-bg, data-kind)
  - Detail: data-player-post-id / data-player-nonce / data-player-content-type
  - Players: POST /wp-admin/admin-ajax.php
    action=mcp_get_available_players&post_id=X&type={movie|episode|...}&nonce=Y
    → data.players[] {name,url,quality,language} (embed URLs → Extractor.extract)
  - Episodes: action=mcs_home_hero_tv_episodes&show_id=X&nonce=Y
  - Search: /page/N/?s=Q ; archives /movies/page/N/, /series/page/N/
- streamed.pk — unreachable (000), retest later

## REA-style JS bundle analysis (SPA shells)
Method: fetch /assets/index-*.js, grep for api hosts + fetch() template paths.
- cinelite.xyz — catalog = plain TMDb (trending/discover/search/genre via
  api.themoviedb.org; duplicates TmdbProvider). Streams = FebBox backend:
  api.cinelite.xyz + /api/febbox/validate?token=, embed.cinelite.wtf.
  Only worth building as a stream-source layer, not a catalog provider.
- movy.sx — backend.movy.sx exists; stream URLs behind CF Turnstile
  (r2.dev Verify_JQN.html interstitial on Play click). Needs WebView
  challenge-solving (KinoGer getDocumentWithCloudflareBypass pattern).
- rivo.st — Next.js SSR; playback via client API + layla.wtf embed script;
  mom.rivo.st/api/script.js analytics. API paths still undiscovered.
- Remaining SPA candidates for same pass: meowtv.ru, flickystream.mov,
  atlantic.st, hollymoviehd.cc, cinema.army, streamingunity.fun
  (streamingunity = Vite SPA, check /build/assets/titles-*.js for API)
- WEBVIEW-BYPASS: DONE — utils/CloudflareDocumentFetch.kt (committed
  811927c3). Shared helper: OkHttp+Jsoup fast-path, WebViewResolver
  fallback on CF markers/403/503, cf_clearance wait, cookie flush,
  serialized via mutex, capped at SEARCH_TIMEOUT+5s.
  Usage: CloudflareDocumentFetch(host="movy.sx").get(url) → Document.
  Consumers still need per-site stream-API verification (see below).

## movy.sx backend (from JS chunks)
- API base: https://backend.movy.sx/v1 (+ /ws websocket)
- Account/player settings under /account/{user}/player — NOT streams
- Stream URLs flow through the post-CF-challenge session (Turnstile on
  r2.dev); one test fixture points at CDN yot.gnicirp.com/_v10/{hash}/{q}/index.m3u8
- Next step: capture the watch-page XHR inside the app WebView after a
  solved challenge (or Playwright with a persistent profile)

## CF 403 sites — Playwright check
- nepu.cc: managed CF challenge, does NOT auto-clear in headless browser —
  needs the interactive WebViewResolver dialog (user solves once,
  cf_clearance persists). CloudflareDocumentFetch covers exactly this flow.
  - SSR catalog /movies/view/{id}-{slug}; play page /movies/play/{id}-{slug}
    embeds window['movie_storage'] {id_movie, hash, expires}
  - GET /api/v1/security/movie-access?id_movie=X&hash=Y&expires=Z&step=1
    → streams {quality: direct-m3u8} + subtitles[]
  - hash rotates per page load → always replay play-page fetch first
  - tvShows=false: episode hashes live in Vue state, not in static HTML
- Reachable but NOT trivially scrapable (SPA shells or JS challenges):
  - rivo.st — Next.js SSR catalog OK, playback via client API + layla.wtf embed script
  - movy.sx — SSR catalog OK (TMDb ids), Play button → CF Turnstile interstitial
    on r2.dev; streams need WebView-challenge solving (KinoGer-style)
  - cinelite.xyz, meowtv.ru, flickystream.mov, atlantic.st, hollymoviehd.cc,
    cinema.army — thin SPA shells (4-6KB), data via client XHR only
  - onlyflix.to, streamingunity.fun — SSR-ish, not yet analyzed
  - CF 403: nepu.cc, netplayz.top, cinemacity.cc
- Playwright notes: streamkiste.bid fails SSL even in browser;
  kinox.me redirects into a scam fake-news chain — avoid

## Manga phase (later)
Full reader subsystem first: Manga/Chapter/Page models, MangaProvider iface,
mobile+TV reader UI, progress store — then the 40 manga sites.

## Arabic region (2025)

- **Akwam** (ak.sv -> akwam.ss): catalog `.entry-box` items at /movies, /series,
  ?page=N paging, /search?q=. Detail pages expose /download/{fileId}/{contentId}/{slug}
  links per quality (data-server/data-quality blocks); each download page links a
  direct MP4 on downet.net -> playable without hoster extractors. Series episodes
  listed under /series/{id}/{slug} as /episode/{id}/... links. IMPLEMENTED.
- **TopCinema** (topcinema.film): WordPress theme movies2023. Movie posts at root
  slugs, watch page at {post}/watch/ lists li.server--item[data-id][data-server]
  with span label. POST {id, i} to wp-content/themes/movies2023/Ajaxat/Single/Server.php
  returns iframe HTML (vidtube/streamwish/doodstream -> Extractor). Series /watch/
  301s to dead topcinema.series domain -> movies only. IMPLEMENTED.
- **Shahid4u** (shaiid4u.net -> shahidd4u.day): SSR catalog, detail pages use
  signed /m/{hash} endpoints (data-player-url etc.) that expire immediately when
  fetched without the site's JS signature - 404 "link expired". Needs JS
  deobfuscation of the /m/ signing scheme. BLOCKED (not down).
- **EgyBest** (egybest.la): renders behind Cloudflare (title present but CF
  markers); needs WebView bypass + per-site stream analysis. BLOCKED.
- **WeCima** (wecima.cx): 403. **Cartoony** (cartoony.net): CF markers, SSR title.

## Blocked-site rollout (WebView bypass phase)

- **Shared infra**: CloudflareDocumentFetch now bridges WebView cookies into
  OkHttp via public WebViewCookieJar (cf_clearance flows into provider
  requests incl. third-party API hosts), plus CfGenericProvider — a
  rendered-DOM scraper with broad card/embed selectors for CF sites whose
  markup cannot be probed statically.
- **Movy (movy.sx) IMPLEMENTED**: __NEXT_DATA__ catalog/search/detail SSR;
  stream API api.wecollege.net: GET /seed?mediaId={tmdbId} -> {seed,ttlMs},
  then GET /{city}/sources?enc=2&seed=...&title&mediaType&year&tmdbId&imdbId
  (&seasonId,&episodeId,&totalSeasons,&altTitle for TV). Response = custom
  encrypted blob, decrypted by MovyCipher port (FNV-1a seed hash + 61-slot
  PRNG + XOR + "mvm1" magic). Cities: miami,portland,austin,dallas (EN),
  munich,berlin (DE), paris (FR), delhi (HI), cancun (ES). Catalog API on
  db.wecollege.net/3 is TMDb-proxy. NOTE: api.wecollege.net is CF-blocked for
  plain curl — in-app the bypass warms cookies; decrypt port untested against
  a live payload.
- **Shahid4u IMPLEMENTED**: SSR catalog via fetcher; watch page at
  /watch/{slug} renders real embeds only post-JS (human-beacon +
  scraper-content /m/ decoys filtered); real iframes -> Extractor.
- **CfGenericProvider instances**: Nepu (nepu.cc,en), Netplayz (netplayz.top,en),
  CinemaCity (cinemacity.cc,en), WeCima (wecima.cx,ar), Cartoony
  (cartoony.net,ar), BurningSeries (burningseries.co,de; tvShows-only),
  EgyBest (egybest.la,ar; vebto SaaS SPA + CF).
- **Cartoony**: SPA, API /api/tvshows + /api/sp/* needs token from obfuscated
  bundle ("Access denied" plain); rendered DOM path via fetcher as fallback.
- **EgyBest**: vebto.com SaaS template; catalog API unverifiable statically;
  rendered-DOM fallback.
- **BurningSeries**: custom JS anti-bot interstitial (cookie-set + reload),
  NOT CF — WebView executes it transparently.
- Remaining honest caveat: CF-challenged sites could not be live-verified
  from this environment (no WebView/device); selectors are broad by design
  and degrade to empty results rather than crashes.

## FR region (2025-02)

- **Flixium (flixium.top) IMPLEMENTED**: Next.js SSR catalog (/movie/{tmdbId},
  /series/{id}); playback behind Cloudflare Turnstile on /movie/{id}/watch ->
  after verify page fetches /api/blinkflux-cached/movie/{id} (proxy to upstream
  zen.blink-n3.site, which is CF-blocked and deliberately fetch-blocked in the
  page's own JS). Provider drives the real watch page in WebView until a
  playable .mp4/.m3u8 URL lands in the DOM; interactive Turnstile solve works
  on mobile + TV via the existing challenge UI. Supabase (zgvyawjcmcplnsxayzdw)
  is user-data only (favorites), not streams.
- **Movix (movix.cash)**: SPA, catalog = pure TMDb; streams = multi-source
  embed aggregator (wiflix, j1f, swiftflow, viper, coflix, frembed, vox, vostfr
  + hosters vidmoly/sibnet/seekstreaming). Source URL templates live in lazy
  chunks — largely overlaps FrembedProvider/TMDb; deferred, documented.
- **purstream.wiki**: portal/landing page only — no catalog markup; deferred.
- **anime-sama.to**: 403. **tv5mondeplus.com**: 403. **arte.tv**: reachable,
  has public API (arte.tv/api/rproxy) — candidate for legal provider like
  ARD/ZDF.

## FR batch 2 (2025-02)

- **Vostfree (vostfree.ws) IMPLEMENTED**: DLE anime site, posts on
  ipv4.vostfree.ws mirror. Episode servers sit in hidden #content_player_N
  elements (sibnet videoid / uqload id / voe+vudeo embed URLs) — no AJAX.
  All hosts map to existing extractors.
- **Miaw (miaw.tv) IMPLEMENTED**: Next.js SSR. /api/search?q= -> JSON
  {data.titles[{kind,slug,title,posterPath}]}. Players are SSR'd as
  data-player-entry/data-player-label + vidzy.org embed URLs
  (movie/{tmdb}/{lang}, serie/{tmdb}/{s}/{e}/{lang}) -> VidzyExtractor.
- **ARTE (arte.tv) IMPLEMENTED**: official public API
  (api.arte.tv/api/emac/v4/{lang}/web + player/v2/config/{lang}/{pid}),
  direct HLS manifests, registered as de+fr instances.
- sekai.one: auth-gated (login wall, /connexion) — deferred.
- yablom.com -> dokimov.com: parked/under-construction — dead.
- vostfree.ws search uses DLE index.php?do=search&story= endpoint.

## Registry reality check (2025-02)

The pre-existing registry is much larger than earlier tallies suggested:
~95 provider entries already exist including StreamingCommunityProvider
(it+en, domain-rotating, VixcloudExtractor), AnimeUnity, AnimeSaturn,
Altadefinizione*/CB01/GuardaSerie/Eurostreaming/StreamingIta (IT region
largely covered), plus FrenchStream/Wiflix/Otakufr/FrenchAnime/FrenchManga.
Always check for an existing *Provider.kt file before writing a new one —
a name collision with the 741-line StreamingCommunityProvider was caught
and reverted (git reset, original restored).

## IT notes

- streamingcommunityz.build verified working against the existing provider's
  model: Inertia data-page props (sliders/titles/loadedSeason.episodes with
  scws_id), /it/iframe/{titleId}?episode_id={ep} -> signed vixcloud.cc/embed
  URL, embed page masterPlaylist {url,params{token,expires,asn}} ->
  playlist/{id}?token&expires&asn = multi-audio HLS + subtitle tracks.
  Season routes: /it/titles/{id}-{slug}/season-{n}. Search: /it/search?q=.
  api/tv/* endpoints need auth; data-page parsing needs none.

## Next high-value work

- **Manga reader subsystem** (still unbuilt): MangaProvider interface,
  chapter/page models, mobile + TV reader UI, manga providers.
- Provider domain updates: many existing providers point at rotated/dead
  domains (verify + update domain lists, e.g. streamingunity.fun vs
  streamingcommunityz.build).
- Android compile verification still outstanding.

## Manga subsystem (2025-02, ce54a233)

New self-contained manga stack, separate from the video Provider registry:
- models/Manga.kt: Manga/MangaChapter/MangaPage (@Parcelize) + MangaCategory
- providers/MangaProvider.kt: interface + registry (MangaProvider.list/find)
- providers/MangaFreakProvider.kt (ww1.mangafreak.me): .latest_item cards,
  /Find/{q} search, /Manga/{slug} -> /Read1_{slug}_{ch} chapters, read pages
  embed ALL page images inline (images.mangafreak.me/mangas/...) — single
  request per chapter
- activities/manga/: MangaBrowserActivity (search+cover grid), 
  MangaChaptersActivity (detail+chapter list), MangaReaderActivity
  (vertical page reader, D-pad safe, prev/next chapter via chapter id list)
- Manifest entries added; themes via ThemeManager.mobileThemeRes
- Verified live: mangafreak catalog/detail/chapter/pages all scraped OK.
- NOT YET: nav-graph/main-UI entry point (launch via MangaBrowserActivity
  intent), progress persistence, more providers (MangaDex unreachable from
  probe network; asuracomic/flamecomics reachable for future batches)

## Manga subsystem follow-ups (2025-02)

- faa9427b FlameComicsProvider (flamecomics.xyz): __NEXT_DATA__ SSR JSON —
  home latestEntries.blocks/popularEntries/staffPicks, /series/{id} detail,
  /series/{id}/{token} chapters with chapter.images dict -> CDN page URLs
  (cdn.flamecomics.xyz/uploads/images/series/{id}/{token}/{file}?{editTime}).
  /browse route for catalog. All live-verified.
- Asura Scans (asuracomic.net): NOT implemented — every route/asset returns
  the same Astro SPA shell, api.asurascans.com 404s; needs in-app WebView
  or runtime XHR capture to find the real API. Deferred, documented.
- 89f2fde5 Manga entry point: top-level MANGA_OPEN preference on both
  settings roots (settings_mobile.xml + settings_tv.xml) launching
  MangaBrowserActivity — bound via bindMangaEntry() in
  SettingsSectionFragment + SettingsTvSectionFragment renderScreen().
  No nav-graph changes; manga stays fully separate from video providers.
- (HEAD) Reading progress: MangaProgressStore (SharedPrefs+JSON, recency
  index cap 40); reader saves chapter+page on scroll/nav and resumes on
  open; chapters dim read rows; browser prepends continue-reading items.
- Still open: Android compile check, more manga providers (MangaDex
  unreachable from probe network).

## Manga providers batch 2

- WeebCentralProvider (weebcentral.com, EN): SSR — home/search cards
  a[href*='/series/{ulid}/{slug}'], /series/{ulid}/full-chapter-list htmx
  endpoint ('Mission 140.5' -> 140.5f), /chapters/{ulid}/images
  ?reading_style=long_strip -> scans-hot.planeptune.us CDN pngs, covers
  derived from ULID (temp.compsci88.com/cover/normal/{ulid}.webp).
  All verified live (159-chapter series OK).
- No Android SDK on this machine -> compile verification still blocked.

## Manga batch 3

- Provider switcher: MangaBrowserActivity header title is a picker
  (AlertDialog, D-pad safe) across MangaProvider.list; switch reloads
  home categories.
- MadaraMangaProvider: parametrized class for WP Madara-theme sites;
  ManhuaPlus instance registered (verified: .page-item-detail cards,
  li.wp-manga-chapter list inline, .reading-content img data-src pages,
  ?s=&post_type=wp-manga search). More Madara sites = 4-line registry
  entry once their baseUrl is confirmed live + same-theme.
  (mangaread.org bot-blocks curl; mgeko.cc empty; mangahere.cc != madara)

## Manga batch 4

- MangahereProvider (mangahere.cc, EN): manga-list-*-cover cards,
  /search?title=, /manga/{slug}/ series, chapters /c{n}/1.html (+v{n}).
  Pages via {dir}chapterfun.ashx?cid&page&key -> packed JS -> JsUnpacker
  -> d[0] relative suffix composed onto '//cdn...' base literal.
  Per-page request loop bounded by imagecount.

## Manga batch 5

- Reader: left/right tap zones scroll 75% viewport, Glide preload of
  first 4 pages, view cache 4.
- MadaraMangaProvider: mangaPath ctor arg; Toonily registered
  (toonily.com uses /serie/{slug}, chapter-{n} pages confirmed).
  Probed: aquamanga/harimanga/zinmanga CF-shells, nightcomic/
  madarascans/mangaeffect dead.

## ES/LA probe (blocked)

- pelisplushd.nz: reachable but JS shell, no SSR card markup -> needs
  runtime XHR capture or CfGenericProvider approach.
- doramasflix.co: reachable, unanalyzed.
- Dead: ww3.cuevana.pro, animeflv.net, repelis24.homes. CF: jkanime.net.
- Manga favorites committed (MangaFavoritesStore + chapters star toggle
  + browser favorites shelf, deduped vs continue-reading).
- DoramasFlix registered as CfGenericProvider es-instance: SSR cards
  /doramas/{slug} + /capitulos/-SxE verified; player client-rendered.
