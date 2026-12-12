package pl.cabicad.backend

import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import java.net.URI
import kotlin.math.max
import kotlin.math.roundToInt

// ---- ostermann.eu pages -------------------------------------------------------------------------------------------

/** An edge band Ostermann recommends for a board ("Pasujące artykuły"): its page, article number, name and match. */
data class OstermannMatch(
    /** "/pl_PL/product/046-1374-obrzeze-abs-oak-white-pory-drewna" */
    val path: String,
    /** "046.1374" */
    val article: String,
    /** "Obrzeże ABS Oak White pory drewna" */
    val name: String,
    /** How well it matches ([OstermannPages.GOOD], [OstermannPages.CLOSE]); null – not said. */
    val match: String?,
)

/** An Ostermann edge band's page: the article, its name, the product group, the widths and thicknesses offered. */
data class OstermannBand(val article: String, val name: String, val group: String?, val widths: List<Double>, val thicknesses: List<Double>)

/**
 * Reads the public, server-rendered pages of ostermann.eu: the commerce sitemap (the pages of other manufacturers'
 * boards – "swiss-krono-d4430-ov-oak-white" – are there to find the Ostermann edge bands matching them), a board's
 * page (`section#edges` – the bands with how well they match: "Pasujące" / "Lekka odchyłka" / "Inna struktura"…, the
 * labels' keys from the page's own `additionalLabels`) and a band's page (the widths and thicknesses – the selects of
 * `label[for=breite]` / `label[for=starke]`).
 */
object OstermannPages {
    /** Matching (`passend`), plain colour (`uni`) and the matt finishes of a matching band. */
    val GOOD = setOf("passend", "uni", "perfect_matt", "excellent_matt", "super_matt")
    /** A slight deviation, another structure, a tip, an alternative / replacement article. */
    val CLOSE = setOf("leichte_abweichung", "abweichende_pragung", "tipp", "alternative_article", "replacement_article")
    /** Not a band (glue…). */
    private val SKIP = setOf("notwendiges_zubehor")
    private val ARTICLE = Regex("^([0-9A-Z]{2,4}\\.[0-9A-Z]{3,6})\\.?\\s+(.+)$")
    private val LOC = Regex("<loc>\\s*([^<\\s]+)\\s*</loc>")
    private val LABELS = Regex("\"additionalLabels\"\\s*:\\s*\\{([^}]*)\\}")
    private val LABEL = Regex("\"([a-z_]+)\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"")
    private val NUMBER = Regex("(\\d+(?:[.,]\\d+)?)")

    /** The `<loc>` addresses of a sitemap (an index or a list of pages). */
    fun locations(xml: String): List<String> = LOC.findAll(xml).map { it.groupValues[1].replace("&amp;", "&") }.toList()

    /**
     * The board pages of a manufacturer ([brandSlug] – "swiss-krono") among the sitemap's addresses: the board's key
     * ("D4430 OV"; no structure in the address – "D344") → paths, in the sitemap's order.
     */
    fun boardPages(locations: List<String>, brandSlug: String, locale: String): Map<String, List<String>> {
        val prefix = "/$locale/product/$brandSlug-"
        val out = LinkedHashMap<String, MutableList<String>>()
        for (loc in locations) {
            val path = runCatching { URI.create(loc).rawPath }.getOrNull() ?: continue
            if (!path.startsWith(prefix)) continue
            val parts = path.removePrefix(prefix).split('-')
            val decor = parts.firstOrNull()?.uppercase()?.takeIf { Regex("^[A-Z]{0,3}\\d{2,6}[A-Z]?$").matches(it) } ?: continue
            val structure = parts.getOrNull(1)?.takeIf { parts.size > 2 && Regex("^[a-z]{2,3}$").matches(it) }?.uppercase()
            out.getOrPut(if (structure == null) decor else "$decor $structure") { mutableListOf() } += path
        }
        return out
    }

    /** The bands a board's page recommends (`section#edges`); none – an empty list. */
    fun matches(html: String, pageUrl: String): List<OstermannMatch> {
        val doc = Jsoup.parse(html, pageUrl)
        val edges = doc.selectFirst("section#edges") ?: return emptyList()
        val labels = labels(html)
        val out = LinkedHashMap<String, OstermannMatch>()
        for (a in edges.select("a[href*=/product/]")) {
            val text = a.text().replace(' ', ' ').trim()
            val m = ARTICLE.find(text) ?: continue
            val path = path(a.absUrl("href"), pageUrl) ?: continue
            if (path in out) continue
            val around = a.parent()?.text()?.replace(text, "")?.trim().orEmpty()
            val keys = labels.filter { (_, label) -> label.isNotEmpty() && around.contains(label, ignoreCase = true) }.keys
            if (keys.any { it in SKIP }) continue
            val match = keys.firstOrNull { it in GOOD } ?: keys.firstOrNull { it in CLOSE } ?: keys.firstOrNull()
            out[path] = OstermannMatch(path, m.groupValues[1], m.groupValues[2].trim(), match)
        }
        return out.values.toList()
    }

    /** The best of a board's matches: the matching ones, else the close ones, else all. */
    fun best(matches: List<OstermannMatch>): List<OstermannMatch> =
        matches.filter { it.match in GOOD }.ifEmpty { matches.filter { it.match in CLOSE } }.ifEmpty { matches }

    /** A band's page (null – not a product page). */
    fun band(html: String): OstermannBand? {
        val doc = Jsoup.parse(html)
        val title = doc.selectFirst("#overview h1, h1")?.text()?.replace(' ', ' ')?.trim() ?: return null
        val m = ARTICLE.find(title) ?: return null
        val group = doc.select("#overview div.grid").firstNotNullOfOrNull { row ->
            val cells = row.children()
            if (cells.size == 2 && cells[0].children().isEmpty() && cells[0].text().isNotBlank() && cells[1].text().contains("brze", true)) cells[1].text().trim() else null
        }
        return OstermannBand(m.groupValues[1], m.groupValues[2].trim(), group, values(doc, "breite"), values(doc, "starke"))
    }

    /** The options of the select after `label[for=<id>]` ("23 mm", "0,4 mm") as numbers. */
    private fun values(doc: org.jsoup.nodes.Document, id: String): List<Double> {
        val label = doc.selectFirst("label[for=$id]") ?: return emptyList()
        var scope: Element? = label.parent()
        var select: Element? = null
        repeat(3) {
            if (select == null) select = scope?.selectFirst("select")
            if (select == null) scope = scope?.parent()
        }
        return select?.select("option")?.mapNotNull { o ->
            if (o.attr("value").isEmpty()) null else NUMBER.find(o.text())?.groupValues?.get(1)?.replace(',', '.')?.toDoubleOrNull()
        }?.filter { it > 0 && it < 1000 }?.map { (it * 10).roundToInt() / 10.0 }?.distinct()?.sorted().orEmpty()
    }

    /** The page's own names of the match labels: key ("passend") → text ("Pasujące"). */
    private fun labels(html: String): Map<String, String> {
        val block = LABELS.find(html)?.groupValues?.get(1)
            ?: return mapOf("passend" to "Pasujące", "leichte_abweichung" to "Lekka odchyłka", "abweichende_pragung" to "Inna struktura", "uni" to "Uni")
        return LABEL.findAll(block).associate { it.groupValues[1] to unescape(it.groupValues[2]) }
    }

    private fun unescape(s: String) = Regex("\\\\u([0-9a-fA-F]{4})").replace(s) { it.groupValues[1].toInt(16).toChar().toString() }.replace("\\/", "/").replace("\\\"", "\"")

    /** Path + query of a link on the page's site (null – another site). */
    private fun path(url: String, pageUrl: String): String? {
        val uri = runCatching { URI.create(url.trim()) }.getOrNull() ?: return null
        val host = runCatching { URI.create(pageUrl).host }.getOrNull()
        if (uri.host != null && host != null && uri.host.removePrefix("www.") != host.removePrefix("www.")) return null
        return uri.rawPath?.takeIf { it.startsWith("/") }
    }
}

// ---- reading the bands of a manufacturer's boards -----------------------------------------------------------------

/** What ostermann.eu said about the boards. */
class OstermannResult(
    /** Board key ("D4430 OV") → the bands for it ([OstermannPages.best]); an empty list – Ostermann has none for it. */
    val boards: Map<String, List<OstermannMatch>>,
    /** Board key → how it was found: "exact" or "decor:D2840 PR" (the same decor in another structure). */
    val found: Map<String, String>,
    /** The bands' pages read (path → band); a band known before is not read again. */
    val bands: Map<String, OstermannBand>,
    /** Board keys not read (a page that failed, or the reading stopped before them). */
    val failed: Set<String>,
    /** Band pages that could not be read. */
    val bandFailures: Set<String>,
    /** Why the reading stopped before the end (the site stopped answering) – null: read to the end. */
    val stopped: String?,
)

/**
 * Reads the Ostermann edge bands matching a manufacturer's boards from ostermann.eu – gently: public pages only,
 * robots.txt, one request every [delayMs] (at least its Crawl-delay), and at the first failure (the site blocks
 * frequent visitors) it stops and gives what it has – the next sync goes on. The sitemap → the board pages of
 * [brandSlug]; for every board its page (the same structure, else the same decor in another one) → the bands it
 * recommends → the pages of the bands not known yet (widths, thicknesses).
 */
class OstermannBandReader(
    private val http: CatalogHttp,
    baseUrl: String,
    private val locale: String,
    private val delayMs: Long,
    private val pause: (Long) -> Unit,
    private val checkInterrupted: () -> Unit,
) {
    private val base = baseUrl.trimEnd('/')

    private class Stop(message: String) : RuntimeException(message)

    /**
     * [keys] – the boards' keys ("D4430 OV"), the ones to read first first; [known] – a band whose page needs no reading
     * (known with its sizes); [progress] – (done, total). Nothing usable at all – [SyncAbort].
     */
    fun read(brandSlug: String, keys: List<String>, known: (OstermannMatch) -> Boolean, progress: (Int, Int) -> Unit): OstermannResult {
        val robots = try {
            RobotsRules.parse(http.get("$base/robots.txt")?.toString(Charsets.UTF_8))
        } catch (e: InterruptedException) {
            throw e
        } catch (e: Exception) {
            throw SyncAbort("ostermann.eu nie odpowiada (${e.message}).")
        }
        val productRoot = "/$locale/product/"
        if (!robots.allowed(productRoot) || !robots.allowed("/$locale/sitemap.xml")) throw SyncAbort("robots.txt ostermann.eu nie pozwala na pobieranie stron produktów.")
        val delay = max(delayMs, robots.crawlDelayMs)
        fun page(path: String): String? {
            if (!robots.allowed(path)) return null
            checkInterrupted()
            pause(delay)
            return try {
                http.get(base + path)?.toString(Charsets.UTF_8)
            } catch (e: InterruptedException) {
                throw e
            } catch (e: Exception) {
                throw Stop(e.message ?: e.javaClass.simpleName)
            }
        }

        // the sitemap: an index → its lists (the commerce one first)
        val pages = try {
            val index = page("/$locale/sitemap.xml") ?: throw SyncAbort("Brak mapy strony ostermann.eu ($base/$locale/sitemap.xml).")
            var locations = OstermannPages.locations(index)
            val lists = locations.filter { it.endsWith(".xml") }.sortedBy { if ("commerce" in it) 0 else 1 }
            if (lists.isNotEmpty()) {
                locations = emptyList()
                for (list in lists) {
                    val path = sitePath(list) ?: continue
                    locations = locations + OstermannPages.locations(page(path) ?: continue)
                    if (OstermannPages.boardPages(locations, brandSlug, locale).isNotEmpty()) break
                }
            }
            OstermannPages.boardPages(locations, brandSlug, locale)
        } catch (e: Stop) {
            throw SyncAbort("ostermann.eu nie odpowiada (${e.message}).")
        }
        if (pages.isEmpty()) throw SyncAbort("Nie znaleziono płyt w mapie strony ostermann.eu – może zmieniła się budowa serwisu.")

        val read = HashMap<String, List<OstermannMatch>>() // board page → its matches
        val boards = LinkedHashMap<String, List<OstermannMatch>>()
        val found = LinkedHashMap<String, String>()
        val bands = LinkedHashMap<String, OstermannBand>()
        val bandFailures = LinkedHashSet<String>()
        var stopped: String? = null
        try {
            keys.forEachIndexed { i, key ->
                progress(i, keys.size)
                val decor = key.substringBefore(' ')
                // the board's own pages, then the same decor in other structures (at most 2 pages each)
                val candidates = pages[key].orEmpty().take(2).map { it to "exact" } +
                    pages.filterKeys { it != key && it.substringBefore(' ') == decor }.entries.flatMap { (k, v) -> v.take(1).map { it to "decor:$k" } }.take(2)
                var best: Pair<List<OstermannMatch>, String>? = null
                for ((path, how) in candidates) {
                    val matches = read.getOrPut(path) { page(path)?.let { OstermannPages.matches(it, base + path) } ?: emptyList() }
                    if (matches.isNotEmpty()) {
                        best = OstermannPages.best(matches) to how
                        break
                    }
                }
                boards[key] = best?.first ?: emptyList()
                best?.let { found[key] = it.second }
            }
            val todo = boards.values.flatten().distinctBy { it.path }.filterNot(known)
            todo.forEachIndexed { i, match ->
                progress(keys.size + i, keys.size + todo.size)
                val band = page(match.path)?.let { OstermannPages.band(it) }
                if (band == null) bandFailures += match.path else bands[match.path] = band
            }
        } catch (e: Stop) {
            stopped = e.message
        }
        return OstermannResult(boards, found, bands, keys.filter { it !in boards }.toSet(), bandFailures, stopped)
    }

    private fun sitePath(url: String): String? {
        val uri = runCatching { URI.create(url.trim()) }.getOrNull() ?: return null
        val host = runCatching { URI.create(base).host }.getOrNull()
        if (uri.host != null && host != null && uri.host.removePrefix("www.") != host.removePrefix("www.")) return null
        return uri.rawPath?.takeIf { it.startsWith("/") }
    }
}

// ---- the bands in the catalog -------------------------------------------------------------------------------------

/**
 * Ostermann's edge bands for a manufacturer's boards, in the catalog – one class for every sync that takes them (Swiss
 * Krono, Pfleiderer). An Ostermann band is one entry for all the manufacturers (`ostermann:band:046.1374`,
 * `ostermann-046-1374` – a white band suits boards of several of them): each sync puts its boards into the band's
 * matching boards and keeps the other manufacturers' ones; a band nobody's board has any more – withdrawn. A board
 * Ostermann has nothing for – a band in its decor "do dobrania" of the manufacturer (`<prefix>band:decor:R20006_RU`,
 * any thickness). Gently: [OstermannBandReader]; a board's page again after [refreshDays] (the dates – [checksFile]);
 * a board not read (not due, the site stopped answering) keeps its bands.
 */
class OstermannBandSync(
    private val store: StoredBoardCatalogRepository,
    private val http: CatalogHttp,
    private val mapper: com.fasterxml.jackson.databind.ObjectMapper,
    baseUrl: String,
    private val locale: String,
    private val delayMs: Long,
    private val refreshDays: Long,
    private val checksFile: java.nio.file.Path,
    /** The manufacturer: "Swiss Krono" – the brand of a band in a board's decor. */
    private val brand: String,
    /** Ostermann's addresses of the manufacturer's boards: "swiss-krono", "pfleiderer". */
    private val brandSlug: String,
    /** The manufacturer's sync keys: "swisskrono:". */
    private val sourcePrefix: String,
) {
    private val base = baseUrl.trim().trimEnd('/')
    private val log = org.slf4j.LoggerFactory.getLogger(javaClass)
    private val ownBandPrefix = "${sourcePrefix}band:"

    val enabled get() = base.isNotEmpty()

    /**
     * The bands of [boards] (board key "R20006 RU" → the board; several boards may share a key – chipboard and MDF of a
     * decor); the counts and problems into [run]; a failure – the run not ok (the next try in 6 h), the boards stay.
     */
    fun sync(run: SyncCounts, boards: List<Pair<String, SyncedDecor>>, pause: (Long) -> Unit, checkInterrupted: () -> Unit, progress: (CatalogSyncProgress) -> Unit) {
        if (!enabled || boards.isEmpty()) return
        val keys = boards.map { it.first }.distinct()
        val idOf = boards.associate { (_, b) -> b.syncKey to store.synced(b.syncKey)?.id }
        val banded = (store.syncedKeys(SHARED_PREFIX) + store.syncedKeys(ownBandPrefix)).flatMap { store.syncedBand(it)?.matchingBoardIds.orEmpty() }.toSet()
        fun hasBand(key: String) = boards.filter { it.first == key }.any { idOf[it.second.syncKey] in banded }
        // a board's page – again after `refreshDays` (Ostermann's matches seldom change); a board without a band – always
        val checks = loadChecks()
        val today = java.time.LocalDate.now()
        val due = keys.filter { key ->
            val last = checks[key]?.let { runCatching { java.time.LocalDate.parse(it) }.getOrNull() }
            last == null || !hasBand(key) || !last.plusDays(refreshDays).isAfter(today)
        }.sortedBy { if (hasBand(it)) 1 else 0 }
        if (due.isEmpty()) return
        val reader = OstermannBandReader(http, base, locale, delayMs, pause, checkInterrupted)
        progress(CatalogSyncProgress("bands", 0, due.size))
        val result = try {
            reader.read(brandSlug, due, { m -> store.syncedBand("$SHARED_PREFIX${m.article}")?.thicknessesFromProducer == true }) { done, total ->
                progress(CatalogSyncProgress("bands", done, total))
            }
        } catch (e: InterruptedException) {
            throw e
        } catch (e: Exception) {
            val why = if (e is SyncAbort) e.message else e.message ?: e.javaClass.simpleName
            run.ok = false
            run.error("obrzeża: $why")
            if (run.message == null) run.message = "Płyty zapisane, obrzeża nie: $why"
            return
        }
        result.bandFailures.forEach { run.error("obrzeże $it: nie da się odczytać strony") }
        saveChecks(checks + result.boards.keys.associateWith { today.toString() })

        // the catalog's boards: id → sync key (for the matching boards of the bands)
        val keyOfId = store.syncedKeys("").mapNotNull { k -> store.synced(k)?.let { it.id to k } }.toMap()
        // own boards not read (not due, the site stopped answering) keep their bands
        val kept = boards.filter { it.first !in result.boards }.mapNotNull { idOf[it.second.syncKey] }.toSet()
        val own = { id: String -> keyOfId[id]?.startsWith(sourcePrefix) == true }
        val items = mutableListOf<SyncedDecor>()
        val seenShared = HashSet<String>()
        val seenOwn = HashSet<String>()

        // Ostermann's bands of the boards read
        val matches = result.boards.values.flatten().distinctBy { it.path }
        for (match in matches) {
            val matched = boards.filter { (key, _) -> result.boards[key].orEmpty().any { it.path == match.path } }.map { it.second }.sortedBy { it.syncKey }
            if (matched.isEmpty()) continue
            val band = result.bands[match.path]
            val article = band?.article ?: match.article
            val key = "$SHARED_PREFIX$article"
            val stored = store.syncedBand(key)
            // the other manufacturers' boards and own boards not read stay matched
            val stay = stored?.matchingBoardIds.orEmpty().filter { !own(it) || it in kept }.mapNotNull { keyOfId[it] }
            val matching = (matched.map { it.syncKey } + stay).distinct().sorted()
            // the texture: the band's board image as long as one of its boards has it, else its first own board's
            val remotes = matching.mapNotNull { store.synced(it)?.remoteImage }.toSet()
            val remote = stored?.remoteImage?.takeIf { it in remotes } ?: remoteOf(matched.first())
            items += SyncedDecor(
                syncKey = key,
                brand = OSTERMANN,
                type = BuiltInBands.DECOR_TYPE,
                seriesCode = article,
                name = band?.name ?: match.name,
                grainMatters = matched.any { it.grainMatters } || stored?.grainMatters == true,
                remoteImage = remote,
                source = SOURCE,
                board = false,
                band = true,
                bandThicknesses = band?.thicknesses?.ifEmpty { null },
                bandWidths = band?.widths?.ifEmpty { null },
                bandId = store.slug("$OSTERMANN-$article"),
                matchingBoardKeys = matching,
            )
            seenShared += key
        }
        // a band of own boards read that no longer suggest it: without them (no board left – withdrawn below)
        for (key in store.syncedKeys(SHARED_PREFIX) - seenShared) {
            val stored = store.syncedBand(key) ?: continue
            val ownIds = stored.matchingBoardIds.filter(own)
            if (ownIds.isEmpty() || ownIds.all { it in kept }) {
                if (stored.matchingBoardIds.isNotEmpty()) seenShared += key
                continue
            }
            val rest = stored.matchingBoardIds.filter { !own(it) || it in kept }.mapNotNull { keyOfId[it] }.sorted()
            if (rest.isEmpty()) continue
            items += SyncedDecor(
                syncKey = key, brand = stored.brand, type = BuiltInBands.DECOR_TYPE, seriesCode = stored.seriesCode, name = stored.name,
                grainMatters = stored.grainMatters, remoteImage = stored.remoteImage, source = stored.source ?: SOURCE,
                board = false, band = true, bandId = stored.id, matchingBoardKeys = rest,
            )
            seenShared += key
        }
        // Ostermann has nothing for the board: a band in its decor, to be found at a supplier
        for (key in result.boards.filterValues { it.isEmpty() }.keys) {
            val matched = boards.filter { it.first == key }.map { it.second }.sortedBy { it.syncKey }
            val board = matched.firstOrNull() ?: continue
            val code = key.replace(' ', '_')
            items += SyncedDecor(
                syncKey = "${ownBandPrefix}decor:$code",
                brand = brand,
                type = BuiltInBands.DECOR_TYPE,
                seriesCode = key,
                name = "${board.name} – obrzeże w dekorze płyty (do dobrania)",
                grainMatters = board.grainMatters,
                remoteImage = remoteOf(board),
                source = FALLBACK_SOURCE,
                board = false,
                band = true,
                bandId = store.slug("$brand-band-$key"),
                matchingBoardKeys = matched.map { it.syncKey },
            )
            seenOwn += "${ownBandPrefix}decor:$code"
        }
        // own bands in the decor of boards not read – kept
        store.syncedKeys(ownBandPrefix).filter { k -> store.syncedBand(k)?.matchingBoardIds.orEmpty().any { it in kept } }.forEach { seenOwn += it }

        run.count(store.applySynced(items.map { it to null }))
        when {
            result.stopped != null -> {
                run.ok = false
                run.error("obrzeża: ostermann.eu przestał odpowiadać (${result.stopped}) – odczytano ${result.boards.size} z ${due.size} płyt")
                if (run.message == null) {
                    run.message = "Obrzeża odczytane dla ${result.boards.size} z ${due.size} płyt – ostermann.eu przestał odpowiadać, reszta przy następnej synchronizacji."
                }
            }
            result.bandFailures.size <= max(5, due.size / 10) -> {
                run.bandsDiscontinued = store.markBandsDiscontinued(SHARED_PREFIX, seenShared) + store.markBandsDiscontinued(ownBandPrefix, seenOwn)
            }
            else -> {
                run.ok = false
                if (run.message == null) run.message = "Nie udało się odczytać ${result.bandFailures.size} stron obrzeży ostermann.eu – żadnego obrzeża nie oznaczono jako wycofane."
            }
        }
    }

    /** The board's image as the catalog has it (the band takes its texture – [StoredBoardCatalogRepository.applySynced]). */
    private fun remoteOf(board: SyncedDecor) = store.synced(board.syncKey)?.remoteImage ?: board.remoteImage

    private fun loadChecks(): Map<String, String> = try {
        if (java.nio.file.Files.isRegularFile(checksFile)) mapper.readValue(checksFile.toFile(), object : com.fasterxml.jackson.core.type.TypeReference<Map<String, String>>() {}) else emptyMap()
    } catch (e: Exception) {
        emptyMap()
    }

    private fun saveChecks(checks: Map<String, String>) {
        try {
            java.nio.file.Files.createDirectories(checksFile.parent)
            mapper.writerWithDefaultPrettyPrinter().writeValue(checksFile.toFile(), checks.toSortedMap())
        } catch (e: Exception) {
            log.warn("Cannot save {}", checksFile, e)
        }
    }

    companion object {
        /** Ostermann's bands – one entry for all the manufacturers: "ostermann:band:046.1374". */
        const val SHARED_PREFIX = "ostermann:band:"
        const val OSTERMANN = "Ostermann"
        const val SOURCE = "ostermann.eu – obrzeże pasujące do płyt"
        const val FALLBACK_SOURCE = "Brak obrzeża w ostermann.eu – obrzeże w dekorze płyty do dobrania u dostawcy"
    }
}
