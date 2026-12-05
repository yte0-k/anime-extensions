package eu.kanade.tachiyomi.animeextension.es.veohentai

import android.util.Base64
import androidx.preference.ListPreference
import androidx.preference.PreferenceScreen
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Track
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.util.asJsoup
import keiyoushi.annotation.Source
import keiyoushi.utils.AnimeHttpLegacySource
import keiyoushi.utils.getPreferencesLazy
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import okhttp3.Response
import org.json.JSONObject
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.io.IOException
import java.security.MessageDigest
import java.util.TimeZone

@Source
abstract class VeoHentai :
    AnimeHttpLegacySource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    private val preferences by getPreferencesLazy()

    companion object {
        private const val PREF_QUALITY_KEY = "preferred_quality"
        private const val PREF_QUALITY_DEFAULT = "1080"
        private val QUALITY_LIST = arrayOf("1080", "720", "480", "360")

        private const val PREF_SERVER_KEY = "preferred_server"
        private const val PREF_SERVER_DEFAULT = "VeoHentai"
        private val SERVER_LIST = arrayOf("VeoHentai")

        private const val WATCH_PREFIX = "/ver/"
        private const val SERIES_PREFIX = "/serie/"
        private const val PLAYER_HOST = "hentaiplayer.com"
        private const val PLAYER_BASE = "https://hentaiplayer.com"
        private const val PLAYER_HELP = "No se pudo obtener el vídeo del reproductor."

        // get-video-url-v2.php y el CDN responden 403 con el User-Agent de la app.
        private const val BROWSER_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"
        private const val MAX_POW = 10_000_000
        private const val CARD_LINKS = "a[href^=/ver/], a[href^=/serie/]"
        private val PAGE_PATH = Regex("""/page/(\d+)/?$""")
        private val EPISODE_NUMBER = Regex("""(?:episodio|cap[ií]tulo)\s+(\d+(?:[.,]\d+)?)""", RegexOption.IGNORE_CASE)
        private val CORE_IDS = Regex("""getElementById\(\s*["']([^"']+)["']\s*\)""")
        private val TOKEN = Regex("""(?is)URLSearchParams\(\s*\{[^}]*?\bc\s*:\s*["']([^"']+)["']""")
        private val TOKEN_FALLBACK = Regex("""\bc\s*:\s*["'](eyJ[A-Za-z0-9_.-]+)["']""")
        private val HEX8 = Regex("""[0-9a-fA-F]{8}""")
        private val TIMESTAMP = Regex("""\d{10,}""")
        private val VIDEO_READY = Regex("""videoReady\s*=\s*["']([^"']+\.mp4[^"']*)["']""", RegexOption.IGNORE_CASE)
        private val FILE_MP4 = Regex("""\bfile\s*:\s*["']([^"']+\.mp4[^"']*)["']""", RegexOption.IGNORE_CASE)
        private val ANY_MP4 = Regex("""https?://[^"'\s<>]+\.mp4[^"'\s<>]*""", RegexOption.IGNORE_CASE)
        private val HTSTREAMING = Regex("""https?://[^"'\s<>]*htstreaming[^"'\s<>]*""", RegexOption.IGNORE_CASE)
        private val EMBED_URL = Regex("""https?://hentaiplayer\.com/v/[A-Za-z0-9_-]+/?""", RegexOption.IGNORE_CASE)
    }

    private data class Challenge(
        val p1: String,
        val p2: String,
        val p3: String,
        val p4: String,
        val timestamp: String,
        val token: String,
    ) {
        val value: String get() = p1 + p2 + p3 + p4 + timestamp
    }

    override fun getAnimeUrl(anime: SAnime): String = contentUrl(anime.url)

    override fun getEpisodeUrl(episode: SEpisode): String = contentUrl(episode.url)

    override fun animeDetailsRequest(anime: SAnime) = GET(getAnimeUrl(anime), headers)

    override fun episodeListRequest(anime: SAnime) = GET(getAnimeUrl(anime), headers)

    override fun videoListRequest(episode: SEpisode) = GET(getEpisodeUrl(episode), headers)

    private fun contentUrl(value: String): String {
        val uri = baseUrl.toHttpUrl().resolve(value) ?: throw IOException("Enlace de VeoHentai no válido.")
        val path = uri.encodedPath.trim('/')
        return if (path.isNotEmpty() && '/' !in path) {
            // Library entries saved before the redesign used /<slug>/.
            uri.newBuilder().encodedPath("$WATCH_PREFIX$path/").build().toString()
        } else {
            uri.toString()
        }
    }

    override fun animeDetailsParse(response: Response): SAnime {
        val document = response.asJsoup()
        val firstGenre = document.selectFirst("main a[href^=/genero/]")
        return SAnime.create().apply {
            title = document.selectFirst("h1")?.text().orEmpty()
            status = SAnime.UNKNOWN
            description = document.selectFirst("meta[property=og:description]")?.attr("content")
            genre = firstGenre?.parent()?.select("a[href^=/genero/]")?.joinToString { it.text() }
            thumbnail_url = document.selectFirst("meta[property=og:image]")?.absUrl("content")?.takeIf(String::isNotBlank)
        }
    }

    override fun popularAnimeRequest(page: Int) = GET(
        "$baseUrl/explorar/?orden=vistas" + if (page > 1) "&pagina=$page" else "",
        headers,
    )

    override fun popularAnimeParse(response: Response): AnimesPage {
        val document = response.asJsoup()
        val animeList = (document.selectFirst("main") ?: document).cards().map { card ->
            SAnime.create().apply {
                title = card.selectFirst("h2, h3, h4")!!.text()
                thumbnail_url = card.selectFirst("img")?.absUrl("src")?.takeIf(String::isNotBlank)
                setUrlWithoutDomain(card.absUrl("href"))
            }
        }
        val currentUrl = response.request.url
        val nextPage = animeList.isNotEmpty() && document.select("nav[aria-label=Paginación] a[href]").any { link ->
            val nextUrl = link.absUrl("href").toHttpUrlOrNull()
            nextUrl != null && nextUrl.host == currentUrl.host && pageNumber(nextUrl) > pageNumber(currentUrl)
        }
        return AnimesPage(animeList, nextPage)
    }

    private fun Element.cards(): List<Element> = select(CARD_LINKS)
        .filter { it.selectFirst("h2, h3, h4")?.text()?.isNotBlank() == true && it.selectFirst("img[src]") != null }
        .distinctBy { it.absUrl("href") }

    private fun pageNumber(url: HttpUrl): Int = url.queryParameter("pagina")?.toIntOrNull()
        ?: PAGE_PATH.find(url.encodedPath)?.groupValues?.get(1)?.toIntOrNull()
        ?: 1

    override fun latestUpdatesParse(response: Response) = popularAnimeParse(response)

    override fun latestUpdatesRequest(page: Int) = GET(pagedUrl("$baseUrl/", page), headers)

    override fun searchAnimeRequest(page: Int, query: String, filters: AnimeFilterList): Request {
        val genre = filters.filterIsInstance<GenreFilter>().firstOrNull()?.toUriPart().orEmpty()
        if (query.isNotBlank()) {
            val url = "$baseUrl/buscar/".toHttpUrl().newBuilder().addQueryParameter("q", query)
            if (page > 1) url.addQueryParameter("pagina", page.toString())
            return GET(url.build().toString(), headers)
        }
        if (genre.isNotEmpty()) return GET(pagedUrl("$baseUrl/$genre/", page), headers)
        return popularAnimeRequest(page)
    }

    private fun pagedUrl(url: String, page: Int): String = if (page == 1) url else "${url}page/$page/"

    override fun searchAnimeParse(response: Response) = popularAnimeParse(response)

    override fun episodeListParse(response: Response): List<SEpisode> {
        val document = response.asJsoup()
        val path = response.request.url.encodedPath
        if (path.startsWith(WATCH_PREFIX)) {
            val episode = SEpisode.create().apply {
                episode_number = 1f
                name = "Capítulo"
                setUrlWithoutDomain(document.location())
            }
            return listOf(episode)
        }
        if (!path.startsWith(SERIES_PREFIX)) return emptyList()

        // The server streams the episode grid outside the initial <main> fragment.
        return document.cards().filter { it.attr("href").startsWith(WATCH_PREFIX) }.mapIndexed { index, card ->
            SEpisode.create().apply {
                name = card.selectFirst("h2, h3, h4")!!.text()
                episode_number = EPISODE_NUMBER.find(name)?.groupValues?.get(1)?.replace(',', '.')?.toFloatOrNull()
                    ?: (index + 1).toFloat()
                setUrlWithoutDomain(card.absUrl("href"))
            }
        }.sortedByDescending { it.episode_number }
    }

    override fun videoListParse(response: Response): List<Video> {
        val document = response.asJsoup()
        val embed = document.select("iframe[src]").firstNotNullOfOrNull {
            it.absUrl("src").toHttpUrlOrNull()?.takeIf { url ->
                url.isHttps && url.host == PLAYER_HOST && url.encodedPath.startsWith("/v/")
            }
        } ?: EMBED_URL.find(document.outerHtml())?.value?.toHttpUrlOrNull()
            ?: throw IOException("No se encontró un reproductor. $PLAYER_HELP")

        val serverList = loadPlayer(embed, response.request.url.toString())
        val playerUrl = findPlayerUrl(serverList)
            ?: throw IOException("No se encontró ningún servidor. $PLAYER_HELP")
        val player = loadPlayer(playerUrl, serverList.location())
        val finalPlayerUrl = player.location().toHttpUrlOrNull() ?: throw IOException(PLAYER_HELP)
        val script = player.select("script").joinToString("\n") { it.data() }
        val subtitles = extractSubtitles(player, playerUrl, finalPlayerUrl, script)
        val videoHeaders = playerHeaders(finalPlayerUrl)

        val coreUrl = player.select("script[src]").firstNotNullOfOrNull { scriptTag ->
            finalPlayerUrl.resolve(scriptTag.attr("src"))
                ?.takeIf { "player-core-v2.php" in it.toString() }
        }

        if (coreUrl != null) {
            // Player nuevo: resuelve el reto de player-core-v2.php.
            // El CDN rechaza el TLS de mpv, así que se reproduce a través del proxy local.
            val videoUrl = extractCoreVideo(player, finalPlayerUrl, coreUrl)
            return listOf(
                Video(
                    videoUrl = VeoHentaiProxy.proxyUrl(client, videoUrl, videoHeaders),
                    videoTitle = "VeoHentai - MP4",
                    headers = videoHeaders,
                    subtitleTracks = subtitles,
                ),
            )
        }

        // Players que traen el MP4 directamente en player.php.
        val legacy = legacyVideos(player, finalPlayerUrl, script, subtitles, videoHeaders)
        if (legacy.isNotEmpty()) return legacy

        val directUrl = extractDirectMp4(player.outerHtml(), playerUrl, finalPlayerUrl)
            ?: throw IOException("No se encontró el vídeo en el reproductor. $PLAYER_HELP")
        return listOf(
            Video(
                videoUrl = directUrl,
                videoTitle = "VeoHentai - MP4",
                headers = videoHeaders,
                subtitleTracks = subtitles,
            ),
        )
    }

    private fun findPlayerUrl(document: Document): HttpUrl? {
        val dataId = document.select("li[data-id]").map { it.attr("data-id") }
            .firstOrNull { "/player.php" in it }
            ?: document.select("[data-id]").map { it.attr("data-id") }
                .firstOrNull { "/player.php" in it }
            ?: return null
        return when {
            dataId.startsWith("http://") || dataId.startsWith("https://") -> dataId.toHttpUrlOrNull()
            dataId.startsWith("//") -> "https:$dataId".toHttpUrlOrNull()
            else -> "$PLAYER_BASE/${dataId.trimStart('/')}".toHttpUrlOrNull()
        }
    }

    private fun extractCoreVideo(player: Document, playerUrl: HttpUrl, coreUrl: HttpUrl): String {
        val coreScript = loadText(coreUrl.toString(), referer = playerUrl.toString())
        val challenge = extractChallenge(player, coreScript)

        val startedAt = System.currentTimeMillis()
        val pow = solvePow(challenge.value)
        val elapsed = System.currentTimeMillis() - startedAt
        val fingerprint = Base64.encodeToString(
            buildFingerprint(elapsed).toByteArray(Charsets.UTF_8),
            Base64.NO_WRAP,
        )

        val apiUrl = "$PLAYER_BASE/get-video-url-v2.php".toHttpUrl().newBuilder()
            .addQueryParameter("c", challenge.token)
            .addQueryParameter("p1", challenge.p1)
            .addQueryParameter("p2", challenge.p2)
            .addQueryParameter("p3", challenge.p3)
            .addQueryParameter("p4", challenge.p4)
            .addQueryParameter("t", challenge.timestamp)
            .addQueryParameter("pow", pow)
            .addQueryParameter("fp", fingerprint)
            .addQueryParameter("df", "")
            .build()

        val body = loadText(
            apiUrl.toString(),
            referer = playerUrl.toString(),
            xhr = true,
            userAgent = BROWSER_UA,
        )
        val json = try {
            JSONObject(body)
        } catch (e: Exception) {
            throw IOException("Respuesta no válida de get-video-url-v2.php: ${body.take(300)}")
        }
        return json.optString("url").takeIf { it.isNotBlank() && it != "null" }
            ?: throw IOException("El servidor no devolvió una URL de vídeo: ${body.take(300)}")
    }

    private fun extractChallenge(player: Document, coreScript: String): Challenge {
        val ids = CORE_IDS.findAll(coreScript).map { it.groupValues[1] }.take(5).toList()
        if (ids.size == 5) {
            val p1 = player.getElementById(ids[0])?.firstDataValue(HEX8)
            val p2 = player.getElementById(ids[1])?.attr("value")?.takeIf { HEX8.matches(it) }
            val p3 = player.getElementById(ids[2])?.firstDataValue(HEX8)
            val p4 = player.getElementById(ids[3])?.text()?.trim()?.takeIf { HEX8.matches(it) }
            val timestamp = player.getElementById(ids[4])?.firstDataValue(TIMESTAMP)
            if (p1 != null && p2 != null && p3 != null && p4 != null && timestamp != null) {
                return Challenge(p1, p2, p3, p4, timestamp, extractToken(coreScript))
            }
        }
        return extractGenericChallenge(player, coreScript)
    }

    private fun extractGenericChallenge(player: Document, coreScript: String): Challenge {
        val blocks = player.select("div[style]").filter {
            it.attr("style").replace(" ", "").lowercase().contains("left:-9999px")
        }
        val block = blocks.asReversed().firstOrNull { it.selectFirst("span")?.hasAttr("id") == true }
            ?: blocks.lastOrNull()
            ?: throw IOException("No se encontró el reto del reproductor. $PLAYER_HELP")

        val p1 = block.select("span").firstNotNullOfOrNull { it.firstDataValue(HEX8) }
        val p2 = block.select("input[value]").firstNotNullOfOrNull {
            it.attr("value").takeIf { value -> HEX8.matches(value) }
        }
        val p3 = block.select("div").firstNotNullOfOrNull { it.firstDataValue(HEX8) }
        val p4 = block.selectFirst("template p")?.text()?.trim()?.takeIf { HEX8.matches(it) }
        val timestamp = block.select("span").firstNotNullOfOrNull { it.firstDataValue(TIMESTAMP) }

        if (p1 == null || p2 == null || p3 == null || p4 == null || timestamp == null) {
            throw IOException("No se pudo leer el reto del reproductor. $PLAYER_HELP")
        }
        return Challenge(p1, p2, p3, p4, timestamp, extractToken(coreScript))
    }

    private fun extractToken(coreScript: String): String = (TOKEN.find(coreScript) ?: TOKEN_FALLBACK.find(coreScript))?.groupValues?.get(1)
        ?: throw IOException("No se encontró el token del reproductor. $PLAYER_HELP")

    private fun solvePow(challenge: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val prefix = challenge.toByteArray(Charsets.US_ASCII)
        for (i in 0 until MAX_POW) {
            digest.update(prefix)
            digest.update(Integer.toHexString(i).toByteArray(Charsets.US_ASCII))
            val hash = digest.digest()
            if (hash[0] == 0.toByte() && hash[1] == 0.toByte()) {
                return Integer.toHexString(i)
            }
        }
        throw IOException("No se pudo resolver la verificación del reproductor.")
    }

    private fun buildFingerprint(elapsedMs: Long): String {
        // Valores plausibles de un Chrome de escritorio; el servidor los usa
        // como parte del reto, pero no hace falta que coincidan con el equipo.
        val timezone = -TimeZone.getDefault().getOffset(System.currentTimeMillis()) / 60_000
        val elapsed = maxOf(2100L, elapsedMs)
        return buildString {
            append("{\"t\":$elapsed,\"i\":0,\"mc\":0,\"tc\":0,\"cc\":0,\"kc\":0,")
            append("\"mm\":[],\"tm\":[],\"b\":{")
            append("\"sw\":1920,\"sh\":1080,\"aw\":1920,\"ah\":1040,\"cd\":24,")
            append("\"tz\":$timezone,\"hc\":8,\"dm\":8,\"pl\":\"Win32\",\"lang\":\"es-ES\",")
            append("\"dpr\":1,\"ww\":1920,\"wh\":969,\"touch\":false,")
            append("\"w\":\"ANGLE (NVIDIA, NVIDIA GeForce GTX 1050 Ti Direct3D11 vs_5_0 ps_5_0, D3D11)\",")
            append("\"v\":\"Google Inc. (NVIDIA)\"}}")
        }
    }

    private fun extractSubtitles(
        player: Document,
        sourcePlayerUrl: HttpUrl,
        resolvedPlayerUrl: HttpUrl,
        script: String,
    ): List<Track> {
        val tracks = playerEntries(script, "tracks").mapNotNull { entry ->
            val kind = playerField(entry, "kind")
            if (kind != null && kind !in listOf("captions", "subtitles")) return@mapNotNull null
            val file = playerField(entry, "file") ?: return@mapNotNull null
            val url = resolveHttps(resolvedPlayerUrl, file) ?: return@mapNotNull null
            Track(
                url,
                playerField(entry, "label") ?: playerField(entry, "srclang") ?: "Subtítulos",
            )
        }.toMutableList()

        if (tracks.isEmpty()) {
            val subtitleUrl = HTSTREAMING.find(player.outerHtml())?.value
                ?.let { resolveHttps(resolvedPlayerUrl, it) }
                ?: sourcePlayerUrl.queryParameter("s")?.let(::decodeHttpUrl)
                    ?.let { resolveHttps(resolvedPlayerUrl, it) }
            if (subtitleUrl != null) {
                tracks += Track(subtitleUrl, "Subtítulos")
            }
        }
        return tracks.distinctBy { it.url }
    }

    private fun legacyVideos(
        player: Document,
        playerUrl: HttpUrl,
        script: String,
        subtitles: List<Track>,
        videoHeaders: Headers,
    ): List<Video> {
        val sources = player.select("video[src], video source[src]").map { it.absUrl("src") to it.attr("label") } +
            playerEntries(script, "sources").mapNotNull { entry ->
                playerField(entry, "file")?.let { it to playerField(entry, "label").orEmpty() }
            }
        return sources.mapNotNull { (file, quality) ->
            val url = resolveHttps(playerUrl, file) ?: return@mapNotNull null
            val type = when (url.substringBefore('?').substringAfterLast('.').lowercase()) {
                "m3u8" -> "HLS"
                "mp4" -> "MP4"
                else -> "Video"
            }
            Video(
                videoUrl = url,
                videoTitle = "VeoHentai - ${quality.ifBlank { type }}",
                headers = videoHeaders,
                subtitleTracks = subtitles,
            )
        }.distinctBy { it.videoUrl }
    }

    private fun extractDirectMp4(
        playerHtml: String,
        sourcePlayerUrl: HttpUrl,
        resolvedPlayerUrl: HttpUrl,
    ): String? {
        val candidates = buildList {
            VIDEO_READY.find(playerHtml)?.groupValues?.get(1)?.let { add(it) }
            sourcePlayerUrl.queryParameter("u")?.let(::decodeHttpUrl)?.let { add(it) }
            FILE_MP4.find(playerHtml)?.groupValues?.get(1)?.let { add(it) }
            ANY_MP4.find(playerHtml)?.value?.let { add(it) }
        }
        return candidates.firstNotNullOfOrNull { resolveHttps(resolvedPlayerUrl, it) }
    }

    private fun playerHeaders(playerUrl: HttpUrl): Headers {
        val origin = "${playerUrl.scheme}://${playerUrl.host}"
        return headers.newBuilder()
            .set("User-Agent", BROWSER_UA)
            .set("Referer", "$origin/")
            .set("Origin", origin)
            .set("Accept", "*/*")
            .build()
    }

    private fun resolveHttps(base: HttpUrl, value: String): String? = value
        .takeIf { it.isNotBlank() }
        ?.let(base::resolve)
        ?.takeIf { it.isHttps }
        ?.toString()

    private fun decodeBase64Url(value: String): String? {
        val padded = value + "=".repeat((4 - value.length % 4) % 4)
        val urlSafe = value.any { it == '-' || it == '_' }
        val flags = if (urlSafe) Base64.URL_SAFE else Base64.DEFAULT
        val fallbackFlags = if (urlSafe) Base64.DEFAULT else Base64.URL_SAFE
        return try {
            String(Base64.decode(padded, flags or Base64.NO_WRAP), Charsets.UTF_8)
        } catch (e: IllegalArgumentException) {
            try {
                String(Base64.decode(padded, fallbackFlags or Base64.NO_WRAP), Charsets.UTF_8)
            } catch (e2: IllegalArgumentException) {
                null
            }
        }
    }

    private fun decodeHttpUrl(value: String): String? {
        val decoded = if (value.startsWith("http://") || value.startsWith("https://")) {
            value
        } else {
            decodeBase64Url(value)
        }
        return decoded?.takeIf { it.startsWith("http://") || it.startsWith("https://") }
    }

    private fun Element.firstDataValue(pattern: Regex): String? {
        for (attribute in attributes()) {
            if (attribute.key.startsWith("data-") && pattern.matches(attribute.value)) {
                return attribute.value
            }
        }
        return null
    }

    private fun loadPlayer(url: HttpUrl, referer: String? = null): Document {
        val requestHeaders = referer?.let { headers.newBuilder().set("Referer", it).build() } ?: headers
        return client.newCall(GET(url.toString(), requestHeaders)).execute().use { response ->
            if (!response.isSuccessful) throw IOException("El reproductor respondió HTTP ${response.code}. $PLAYER_HELP")
            response.asJsoup()
        }
    }

    private fun loadText(
        url: String,
        referer: String? = null,
        xhr: Boolean = false,
        userAgent: String? = null,
    ): String {
        val requestHeaders = headers.newBuilder().apply {
            if (referer != null) set("Referer", referer)
            if (xhr) {
                set("X-Requested-With", "XMLHttpRequest")
                set("Accept", "application/json, text/javascript, */*; q=0.01")
            }
            if (userAgent != null) {
                set("User-Agent", userAgent)
                set("Accept-Language", "es-ES,es;q=0.9,en;q=0.8")
            }
        }.build()
        return client.newCall(GET(url, requestHeaders)).execute().use { response ->
            if (!response.isSuccessful) throw IOException("El reproductor respondió HTTP ${response.code}. $PLAYER_HELP")
            response.body.string()
        }
    }

    private fun playerEntries(script: String, key: String): List<String> {
        val entries = Regex("""\b$key["']?\s*:\s*\[([^\]]*)\]""").find(script)?.groupValues?.get(1).orEmpty()
        return Regex("""\{([^}]*)\}""").findAll(entries).map { it.groupValues[1] }.toList()
    }

    private fun playerField(entry: String, key: String): String? = Regex("""(?s)\b$key["']?\s*:\s*(["'])(.*?)\1""").find(entry)
        ?.groupValues?.get(2)?.replace("\\/", "/")?.takeIf(String::isNotBlank)

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT)!!
        val server = preferences.getString(PREF_SERVER_KEY, PREF_SERVER_DEFAULT)!!
        return this.sortedWith(
            compareBy(
                { it.videoTitle.contains(server, true) },
                { it.videoTitle.contains(quality) },
                { Regex("""(\d+)p""").find(it.videoTitle)?.groupValues?.get(1)?.toIntOrNull() ?: 0 },
            ),
        ).reversed()
    }

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        AnimeFilter.Header("La búsqueda por texto ignora el filtro"),
        GenreFilter(),
    )

    private class GenreFilter :
        UriPartFilter(
            "Género",
            arrayOf(
                Pair("<Seleccionar>", ""),
                Pair("3D", "genero/3d"),
                Pair("Ahegao", "genero/ahegao"),
                Pair("Anal", "genero/anal"),
                Pair("Bondage", "genero/bondage"),
                Pair("Casadas", "genero/casadas"),
                Pair("Censurado", "genero/censurado"),
                Pair("Chikan", "genero/chikan"),
                Pair("Corridas", "genero/corridas"),
                Pair("Ecchi", "genero/ecchi"),
                Pair("Enfermeras", "genero/enfermeras"),
                Pair("Escolares", "genero/hentai-escolares"),
                Pair("Fantasia", "genero/fantasia"),
                Pair("Futanari", "genero/futanari"),
                Pair("Gore", "genero/gore"),
                Pair("Hardcore", "genero/hardcore"),
                Pair("Harem", "genero/harem"),
                Pair("Incesto", "genero/incesto"),
                Pair("Josei", "genero/josei"),
                Pair("Juegos Sexuales", "genero/juegos-sexuales"),
                Pair("Lesbiana", "genero/lesbiana"),
                Pair("Lolicon", "genero/lolicon"),
                Pair("Maids", "genero/maids"),
                Pair("Manga", "genero/manga"),
                Pair("Masturbación", "genero/masturbacion"),
                Pair("Milfs", "genero/milfs"),
                Pair("Netorare", "genero/netorare"),
                Pair("Ninfomania", "genero/ninfomania"),
                Pair("Ninjas", "genero/ninjas"),
                Pair("Orgias", "genero/orgias"),
                Pair("Romance", "genero/romance"),
                Pair("Sexo oral", "genero/sexo-oral"),
                Pair("Shota", "genero/shota"),
                Pair("Sin Censura", "genero/hentai-sin-censura"),
                Pair("Softcore", "genero/softcore"),
                Pair("Succubus", "genero/succubus"),
                Pair("Teacher", "genero/teacher"),
                Pair("Tentaculos", "genero/tentaculos"),
                Pair("Tetonas", "genero/tetonas"),
                Pair("Vanilla", "genero/vanilla"),
                Pair("Violacion", "genero/violacion"),
                Pair("Virgenes", "genero/virgenes"),
                Pair("Yaoi", "genero/yaoi"),
                Pair("Yuri", "genero/yuri"),
            ),
        )

    private open class UriPartFilter(displayName: String, val vals: Array<Pair<String, String>>) : AnimeFilter.Select<String>(displayName, vals.map { it.first }.toTypedArray()) {
        fun toUriPart() = vals[state].second
    }

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        ListPreference(screen.context).apply {
            key = PREF_SERVER_KEY
            title = "Preferred server"
            entries = SERVER_LIST
            entryValues = SERVER_LIST
            setDefaultValue(PREF_SERVER_DEFAULT)
            summary = "%s"

            setOnPreferenceChangeListener { _, newValue ->
                val selected = newValue as String
                val index = findIndexOfValue(selected)
                val entry = entryValues[index] as String
                preferences.edit().putString(key, entry).commit()
            }
        }.also(screen::addPreference)

        ListPreference(screen.context).apply {
            key = PREF_QUALITY_KEY
            title = "Preferred quality"
            entries = QUALITY_LIST
            entryValues = QUALITY_LIST
            setDefaultValue(PREF_QUALITY_DEFAULT)
            summary = "%s"

            setOnPreferenceChangeListener { _, newValue ->
                val selected = newValue as String
                val index = findIndexOfValue(selected)
                val entry = entryValues[index] as String
                preferences.edit().putString(key, entry).commit()
            }
        }.also(screen::addPreference)
    }
}
