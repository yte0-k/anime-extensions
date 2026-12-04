package eu.kanade.tachiyomi.animeextension.es.veohentai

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
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import okhttp3.Response
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.io.IOException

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
        private const val PLAYER_HELP = "Abre el episodio en WebView para reproducirlo y completa la verificación si aparece."
        private const val CARD_LINKS = "a[href^=/ver/], a[href^=/serie/]"
        private val PAGE_PATH = Regex("""/page/(\d+)/?$""")
        private val EPISODE_NUMBER = Regex("""(?:episodio|cap[ií]tulo)\s+(\d+(?:[.,]\d+)?)""", RegexOption.IGNORE_CASE)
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
        } ?: throw IOException("No se encontró un reproductor. $PLAYER_HELP")

        val serverList = loadPlayer(embed)
        val player = serverList.selectFirst(".servers li[data-id]")?.absUrl("data-id")?.toHttpUrlOrNull()
            ?.takeIf { it.isHttps && it.host == PLAYER_HOST }
            ?.let { loadPlayer(it, serverList.location()) }
            ?: serverList

        val script = player.select("script:containsData(jwplayer)").joinToString("\n") { it.data() }
        val playerUrl = player.location().toHttpUrlOrNull() ?: throw IOException(PLAYER_HELP)
        val subtitles = playerEntries(script, "tracks").mapNotNull { entry ->
            val kind = playerField(entry, "kind")
            if (kind != null && kind !in listOf("captions", "subtitles")) return@mapNotNull null
            val url = playerField(entry, "file")?.let(playerUrl::resolve)?.takeIf { it.isHttps }
                ?: return@mapNotNull null
            Track(url.toString(), playerField(entry, "label") ?: playerField(entry, "srclang") ?: "Subtítulos")
        }

        val sources = player.select("video[src], video source[src]").map { it.absUrl("src") to it.attr("label") } +
            playerEntries(script, "sources").mapNotNull { entry ->
                playerField(entry, "file")?.let { it to playerField(entry, "label").orEmpty() }
            }
        val videos = sources.mapNotNull { (file, quality) ->
            val url = file.takeIf(String::isNotBlank)?.let(playerUrl::resolve)?.takeIf { it.isHttps }
                ?: return@mapNotNull null
            val type = when (url.encodedPath.substringAfterLast('.').lowercase()) {
                "m3u8" -> "HLS"
                "mp4" -> "MP4"
                else -> "Video"
            }
            val referer = if (url.host == playerUrl.host) playerUrl else playerUrl.resolve("/")!!
            Video(
                videoUrl = url.toString(),
                videoTitle = "VeoHentai - ${quality.ifBlank { type }}",
                headers = headers.newBuilder().set("Referer", referer.toString()).build(),
                subtitleTracks = subtitles,
            )
        }
        if (videos.isEmpty()) throw IOException(PLAYER_HELP)
        return videos.distinctBy { it.videoUrl }
    }

    private fun loadPlayer(url: HttpUrl, referer: String? = null): Document {
        val playerHeaders = referer?.let { headers.newBuilder().set("Referer", it).build() } ?: headers
        return client.newCall(GET(url.toString(), playerHeaders)).execute().use { response ->
            if (!response.isSuccessful) throw IOException("El reproductor respondió HTTP ${response.code}. $PLAYER_HELP")
            response.asJsoup()
        }
    }

    private fun playerEntries(script: String, key: String): List<String> {
        val entries = Regex("""\b$key["']?\s*:\s*\[([^]]*)]""").find(script)?.groupValues?.get(1).orEmpty()
        return Regex("""\{([^}]*)}""").findAll(entries).map { it.groupValues[1] }.toList()
    }

    private fun playerField(entry: String, key: String): String? = Regex("""\b$key["']?\s*:\s*(["'])(.*?)\1""").find(entry)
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
