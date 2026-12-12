package pl.cabicad.backend

import com.fasterxml.jackson.databind.ObjectMapper
import org.jsoup.Jsoup
import org.jsoup.parser.Parser
import org.springframework.beans.factory.annotation.Value
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import java.net.URI
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

// ---- egger.com pages ----------------------------------------------------------------------------------------------

/** An image of a decor page: its URL (`…/original.png`) and the real size the page gives ("około 2.311 x 1.300 mm"). */
data class EggerImage(val url: String, val shortMm: Double, val longMm: Double)

/** What a decor page of egger.com says about the decor. */
data class EggerDecor(
    val key: String,
    /** "H3332 ST10" */
    val seriesCode: String,
    /** "Dąb Nebraska szary" */
    val name: String,
    val grainMatters: Boolean,
    /** Egger's product groups of the decor, e.g. PG_MELAMINFACEDBOARDS (decorative boards), PG_EDGING. */
    val products: Set<String>,
    /** The largest image with a real size – the board scan. */
    val boardImage: EggerImage?,
)

/** Reads the public pages of egger.com: the sitemap and the server-rendered decor pages. */
object EggerPages {
    /** Egger's product group of decorative chipboards (Eurodekor) – the decors CabiCAD takes as boards. */
    const val BOARDS = "PG_MELAMINFACEDBOARDS"
    /** Egger's product group of edge bands – the decors CabiCAD takes as edge bands. */
    const val EDGING = "PG_EDGING"
    private val KEY = Regex("^[A-Za-z0-9]{1,12}_[A-Za-z0-9]{1,8}$")
    private val SIZE = Regex("około\\s+([0-9][0-9.,]*)\\s*[x×]\\s*([0-9][0-9.,]*)\\s*mm", RegexOption.IGNORE_CASE)
    private val PRODUCT = Regex("producttype=([A-Za-z_]+)")

    /** The sitemaps of the decor pages listed in the sitemap index (only their paths – they are fetched from our base URL). */
    fun decorSitemaps(indexXml: String): List<String> =
        Jsoup.parse(indexXml, "", Parser.xmlParser()).select("sitemap > loc")
            .mapNotNull { path(it.text()) }
            .filter { "pimedp" in it }

    /** Decor key ("H3332_10") → path + query of its page in [countryPath] (the first of a decor's collections). */
    fun decorPages(sitemapXml: String, countryPath: String): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for (loc in Jsoup.parse(sitemapXml, "", Parser.xmlParser()).select("url > loc")) {
            val path = path(loc.text()) ?: continue
            if (!path.startsWith(countryPath)) continue
            val key = path.substring(countryPath.length).substringBefore('?').substringBefore('/')
            if (KEY.matches(key)) out.putIfAbsent(key, path)
        }
        return out
    }

    /** The decor of a page (null – not a decor page: no h1). */
    fun decor(html: String, key: String, pageUrl: String): EggerDecor? {
        val doc = Jsoup.parse(html, pageUrl)
        val title = doc.selectFirst("h1")?.text()?.replace(Regex("\\s+"), " ")?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val code = key.substringBefore('_').uppercase()
        val structure = key.substringAfter('_').let { if (it.all(Char::isDigit)) "ST$it" else it.uppercase() }
        val words = title.split(' ')
        val seriesCode: String
        val name: String
        if (words.size >= 2 && words[0].equals(code, ignoreCase = true)) {
            seriesCode = "${words[0]} ${words[1]}".uppercase()
            name = words.drop(2).joinToString(" ").ifEmpty { title }
        } else {
            seriesCode = "$code $structure"
            name = title
        }
        // "Dekor ułożony kierunkowo: Tak / Nie"; plain colours have NCS / RAL facts instead – U… (uni), W… (white)
        val directional = doc.select("[data-track-component=Fact]")
            .firstOrNull { it.text().contains("kierunkow", true) || it.text().contains("directional", true) }
            ?.select("span")?.lastOrNull()?.text()?.trim()?.lowercase()
        val grain = when (directional) {
            "tak", "yes" -> true
            "nie", "no" -> false
            else -> !code.startsWith("U") && !code.startsWith("W")
        }
        val products = doc.select("a[href*=producttype=]").mapNotNull { PRODUCT.find(it.attr("href"))?.groupValues?.get(1) }.toSet()
        val image = doc.select("egger-imagemediastageelement").mapNotNull { element ->
            val src = element.selectFirst("img[src]")?.absUrl("src")?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            val size = element.select("p").firstNotNullOfOrNull { SIZE.find(it.text()) } ?: return@mapNotNull null
            val a = number(size.groupValues[1]) ?: return@mapNotNull null
            val b = number(size.groupValues[2]) ?: return@mapNotNull null
            if (a < 10 || b < 10) null else EggerImage(src, min(a, b), max(a, b))
        }.maxByOrNull { it.shortMm * it.longMm }
        return EggerDecor(key, seriesCode, name, grain, products, image)
    }

    /** The URL to download an image in [width] px: the CDN scales `original.jpg` ("srcext=png" – of the PNG original). */
    fun downloadUrl(imageUrl: String, width: Int): String {
        val base = imageUrl.substringBefore('?')
        return if (base.endsWith("/original.png")) base.removeSuffix("original.png") + "original.jpg?width=$width&srcext=png" else imageUrl
    }

    /** "2.311" → 2311 (dots – thousands, a comma – decimals). */
    private fun number(text: String) = text.replace(".", "").replace(',', '.').toDoubleOrNull()

    private fun path(url: String): String? {
        val uri = runCatching { URI.create(url.trim()) }.getOrNull() ?: return null
        val path = uri.rawPath?.takeIf { it.startsWith("/") } ?: return null
        return path + (uri.rawQuery?.let { "?$it" } ?: "")
    }
}

// ---- the sync -----------------------------------------------------------------------------------------------------

/**
 * Keeps the Egger decors of the board catalog up to date with egger.com: a background job (checked every hour, a run
 * every [CatalogSyncSettings.intervalDays] days) reads the public sitemap and the decor pages of the Polish site – one
 * request every `request-delay-ms` (or robots.txt's Crawl-delay), and only when robots.txt allows it. A decor of
 * decorative chipboards becomes a board of the catalog, a decor Egger makes as an edge band – an edge band (matched to
 * the board of the decor): code, name, grain direction, the board scan as its texture
 * (downloaded only when the page shows a new image) with its real size. Thicknesses are not on the pages – the decors
 * have none (any thickness entered by hand) until a source of the manufacturer's thicknesses exists. Decors gone from
 * the site are marked, not removed (projects use them). The state – `<data-dir>/catalog-sync.json`.
 */
@Component
class EggerCatalogSync(
    store: StoredBoardCatalogRepository,
    http: CatalogHttp,
    mapper: ObjectMapper,
    @Value("\${cabicad.data-dir:./data}") dataDir: String,
    @Value("\${cabicad.catalog.egger-sync.enabled:true}") schedulerEnabled: Boolean,
    @Value("\${cabicad.catalog.egger-sync.base-url:https://www.egger.com}") baseUrl: String,
    @Value("\${cabicad.catalog.egger-sync.image-host:cdn.egger.com}") private val imageHost: String,
    @Value("\${cabicad.catalog.egger-sync.country-path:/pl/meble-i-aranzacja-wnetrz/dekory/}") private val countryPath: String,
    @Value("\${cabicad.catalog.egger-sync.request-delay-ms:1000}") private val requestDelayMs: Long,
    @Value("\${cabicad.catalog.egger-sync.image-width:1024}") private val imageWidth: Int,
) : CatalogSyncJob(store, http, mapper, dataDir, "catalog-sync.json", schedulerEnabled, baseUrl) {
    override val sourceId = SOURCE_ID
    override val sourceName = BRAND
    override val schedulerEnv = "CABICAD_EGGER_SYNC"

    /** The job: every hour (the first check a minute after the start) – a sync when one is due. */
    @Scheduled(
        initialDelayString = "\${cabicad.catalog.egger-sync.initial-delay-ms:60000}",
        fixedDelayString = "\${cabicad.catalog.egger-sync.check-interval-ms:3600000}",
    )
    fun scheduled() = runIfDue()

    override fun syncSite(run: SyncCounts) {
        val robots = RobotsRules.parse(text("$base/robots.txt"))
        if (!robots.allowed(countryPath) || !robots.allowed(SITEMAP_INDEX)) throw SyncAbort("robots.txt serwisu nie pozwala na pobieranie dekorów.")
        val delay = max(requestDelayMs, robots.crawlDelayMs)
        progress = CatalogSyncProgress("sitemap", 0, 0)
        pause(delay)
        val index = text(base + SITEMAP_INDEX) ?: throw SyncAbort("Brak mapy strony ($base$SITEMAP_INDEX).")
        val pages = LinkedHashMap<String, String>()
        for (sitemap in EggerPages.decorSitemaps(index)) {
            if (!robots.allowed(sitemap)) continue
            pause(delay)
            val xml = text(base + sitemap) ?: continue
            EggerPages.decorPages(xml, countryPath).forEach { (key, path) -> pages.putIfAbsent(key, path) }
        }
        if (pages.isEmpty()) throw SyncAbort("Mapa strony nie ma dekorów ($countryPath) – może zmieniła się budowa serwisu.")
        run.found = pages.size

        val seen = HashSet<String>()
        val seenBands = HashSet<String>()
        val batch = mutableListOf<Pair<SyncedDecor, SyncedImage?>>()
        fun flush() {
            if (batch.isEmpty()) return
            run.count(store.applySynced(batch.toList()))
            batch.clear()
        }
        var done = 0
        for ((key, path) in pages) {
            checkInterrupted()
            progress = CatalogSyncProgress("decors", done, pages.size)
            val syncKey = SYNC_PREFIX + key
            try {
                if (!robots.allowed(path)) {
                    run.skipped++
                    continue
                }
                pause(delay)
                val html = text(base + path)
                if (html == null) {
                    run.failed++
                    run.error("$key: nie ma strony dekoru")
                    continue
                }
                val decor = EggerPages.decor(html, key, base + path)
                if (decor == null) {
                    run.failed++
                    seen += syncKey
                    seenBands += syncKey
                    run.error("$key: nie da się odczytać strony dekoru")
                    continue
                }
                val asBoard = EggerPages.BOARDS in decor.products
                val asBand = EggerPages.EDGING in decor.products
                if (!asBoard && !asBand) {
                    run.skipped++
                    continue
                }
                if (asBoard) seen += syncKey
                if (asBand) seenBands += syncKey
                val old = store.synced(syncKey)
                val oldBand = store.syncedBand(syncKey)
                val oldRemote = old?.remoteImage ?: oldBand?.remoteImage
                val oldFile = old?.textureFile ?: oldBand?.textureFile
                val picture = decor.boardImage?.takeIf { allowedImage(it.url) }
                var remote = picture?.url
                var image: SyncedImage? = null
                if (picture != null && (oldRemote != picture.url || oldFile == null)) {
                    try {
                        pause(delay)
                        image = texture(picture)
                        run.images++
                    } catch (e: InterruptedException) {
                        throw e
                    } catch (e: Exception) {
                        remote = oldRemote // the next sync tries again
                        run.error("$key: obraz – ${e.message}")
                    }
                }
                batch += SyncedDecor(
                    syncKey = syncKey,
                    brand = BRAND,
                    type = BOARD_TYPE,
                    seriesCode = decor.seriesCode,
                    name = decor.name,
                    grainMatters = decor.grainMatters,
                    remoteImage = remote,
                    source = SOURCE,
                    thicknesses = null, // not on Egger's public decor pages
                    board = asBoard,
                    band = asBand,
                ) to image
                if (batch.size >= BATCH) flush()
            } catch (e: InterruptedException) {
                throw e
            } catch (e: Exception) {
                run.failed++
                seen += syncKey
                seenBands += syncKey
                run.error("$key: ${e.message ?: e.javaClass.simpleName}")
            } finally {
                done++
            }
        }
        flush()
        run.ok = goodEnough(run.failed, pages.size)
        if (run.ok) {
            run.discontinued = store.markDiscontinued(SYNC_PREFIX, seen)
            run.bandsDiscontinued = store.markBandsDiscontinued(SYNC_PREFIX, seenBands)
        } else {
            run.message = "Nie udało się odczytać ${run.failed} z ${pages.size} dekorów – nic nie oznaczono jako wycofane."
        }
    }

    /** The texture of a decor: the scan turned upright when wide (the grain runs along its height), its real size from the
     *  short side the page gives and the scan's proportions. */
    private fun texture(picture: EggerImage): SyncedImage {
        val bytes = http.get(EggerPages.downloadUrl(picture.url, imageWidth)) ?: throw CatalogHttpException("nie ma obrazu")
        val (w, h) = TextureImages.dimensions(bytes) ?: throw CatalogHttpException("to nie jest obraz")
        val image = TextureImages.prepare(bytes, w > h, StoredBoardCatalogRepository.MAX_SIDE)
        val long = picture.shortMm * max(w, h) / min(w, h)
        val size = TextureSize(round1(picture.shortMm), round1(long))
        return SyncedImage(TextureImages.jpeg(image), size, TextureImages.averageColor(image))
    }

    private fun allowedImage(url: String): Boolean {
        val uri = runCatching { URI.create(url) }.getOrNull() ?: return false
        return uri.scheme in setOf("http", "https") && (uri.host == imageHost || uri.host == baseHost)
    }

    private fun round1(value: Double) = (value * 10).roundToInt() / 10.0

    companion object {
        const val SOURCE_ID = "egger"
        const val SYNC_PREFIX = "egger:"
        const val BRAND = "Egger"
        const val BOARD_TYPE = "CHIPBOARD"
        const val SOURCE = "egger.com – synchronizacja"
        const val SITEMAP_INDEX = "/sitemap/index.xml"
        private const val BATCH = 10
    }
}
