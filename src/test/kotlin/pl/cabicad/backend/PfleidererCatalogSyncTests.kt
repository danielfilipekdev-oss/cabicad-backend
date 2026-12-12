package pl.cabicad.backend

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.SerializationFeature
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import org.junit.jupiter.api.Test
import pl.cabicad.backend.SwissKronoCatalogSyncTests.Ostermann.Ref
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The sync of the board catalog with pfleiderer.com (pl-pl) and its bands from ostermann.eu – without the network. */
class PfleidererCatalogSyncTests {
    private val mapper = ObjectMapper().registerKotlinModule().registerModule(JavaTimeModule())
        .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)

    // ---- pages --------------------------------------------------------------------------------------------------

    @Test
    fun `product page - the configurator's decors, thicknesses and structures`() {
        val product = PfleidererPages.product(Site.productPage(Site().decors), mapper)
        assertNotNull(product)
        assertEquals("DecoBoard P2", product.name)
        assertEquals(listOf("R20006", "U12000", "F76044", "W10100", "S60036"), product.decors.map { it.code })
        assertEquals("Dąb Sonoma", product.decors[0].name)
        assertEquals(listOf(8.0, 10.0, 12.0, 13.0, 16.0, 18.0, 19.0, 22.0, 25.0, 28.0, 30.0, 32.0, 38.0), product.thicknesses)
        assertEquals(setOf("CE", "DU", "FL", "HG", "MP", "NW", "RO", "RU", "SD", "SE", "VV"), product.structures)
        assertNull(PfleidererPages.product("<html><body><h1>DecoBoard HDF</h1></body></html>", mapper))
    }

    @Test
    fun `decor page - name, the structures of melamine faced boards, the decor piece and its size`() {
        val decor = PfleidererPages.decor(Site.decorPage(Site.R20006), "R20006", "$BASE/pl-pl/produkty/dekory/szczegoly/r20006")
        assertNotNull(decor)
        assertEquals("Dąb Sonoma", decor.name)
        assertEquals(listOf(PfleidererStructure("RU", "Rustic Wood")), decor.mfbStructures) // RT – only HPL
        assertEquals("$BASE/file_pim/_processed_/b/2/csm_IM_r20006_049dd20a0d.jpg", decor.image)
        assertEquals(2800.0 to 1310.0, decor.imageMm)
        // no piece – the 100 × 100 mm detail
        val white = PfleidererPages.decor(Site.decorPage(Site.W10100), "W10100", "$BASE/x")!!
        assertEquals(100.0 to 100.0, white.imageMm)
        assertEquals(1270.0 to 1270.0, PfleidererPages.size("Fragment dekoru 1.270 x 1.270 mm"))
        assertTrue(PfleidererPages.grain("R20006"))
        assertFalse(PfleidererPages.grain("U12000"))
        assertNull(PfleidererPages.decor("<html><body></body></html>", "X1", BASE))
    }

    // ---- the sync -----------------------------------------------------------------------------------------------

    @Test
    fun `first sync - a board per decor and structure of DecoBoard P2, the texture in its real size, the bands`() {
        val site = Site()
        val (store, sync) = setup(site)
        sync.sync("manual")
        val run = sync.status().lastRun!!
        assertTrue(run.ok, run.message)
        assertEquals(5, run.found)
        assertEquals(1, run.failed) // S60036 – no page
        // R20006 RU; U12000 DU, HG, SD (AL – not DecoBoard P2's); F76044 XM (no P2 structure – the decor's own); W10100 SD
        assertEquals(6, run.added)
        assertEquals(4, run.images)
        val boards = store.catalog().boards.filter { it.brand == "Pfleiderer" }.associateBy { it.id }
        assertEquals(
            setOf("pfleiderer-r20006-ru", "pfleiderer-u12000-du", "pfleiderer-u12000-hg", "pfleiderer-u12000-sd", "pfleiderer-f76044-xm", "pfleiderer-w10100-sd"),
            boards.keys,
        )
        val oak = boards.getValue("pfleiderer-r20006-ru")
        assertEquals("CHIPBOARD", oak.type)
        assertEquals("R20006 RU", oak.seriesCode)
        assertEquals("Dąb Sonoma (Rustic Wood)", oak.name)
        assertTrue(oak.grainMatters)
        assertEquals(listOf(8.0, 10.0, 12.0, 13.0, 16.0, 18.0, 19.0, 22.0, 25.0, 28.0, 30.0, 32.0, 38.0), oak.thicknesses)
        assertEquals("pfleiderer", oak.managed)
        assertEquals(TextureSize(1310.0, 2800.0), oak.textureSize) // a lying piece 2800 × 1310 – upright
        assertEquals(TextureSize(1270.0, 1270.0), boards.getValue("pfleiderer-u12000-sd").textureSize)
        assertEquals(TextureSize(100.0, 100.0), boards.getValue("pfleiderer-w10100-sd").textureSize)
        assertEquals("Czerń Wulkaniczna (Wysoki połysk)", boards.getValue("pfleiderer-u12000-hg").name)
        assertEquals(boards.getValue("pfleiderer-u12000-du").textureUrl, boards.getValue("pfleiderer-u12000-hg").textureUrl)
        assertFalse(boards.getValue("pfleiderer-u12000-sd").grainMatters)
        // the original decor images are closed by robots.txt – only the page's processed ones
        assertTrue(site.requests.none { "/file_pim/Dekorbild/" in it })
        assertEquals("$BASE/robots.txt", site.requests.first())

        // the bands: Ostermann's; nothing at Ostermann – in the decor; every board has one
        val bands = store.bandCatalog().bands.filter { it.managed in setOf("pfleiderer", "ostermann") }.associateBy { it.id }
        for (b in boards.values) assertTrue(bands.values.any { b.id in it.matchingBoardIds }, "no band for ${b.id}")
        assertEquals(listOf("pfleiderer-r20006-ru"), bands.getValue("ostermann-04f-1169").matchingBoardIds)
        assertEquals(listOf(1.0, 2.0), bands.getValue("ostermann-04f-1169").thicknesses)
        assertEquals(oak.textureUrl, bands.getValue("ostermann-04f-1169").textureUrl)
        // DU: its page has no bands – those of the decor in another structure; HG: a close one only
        assertEquals(listOf("pfleiderer-u12000-du", "pfleiderer-u12000-hg", "pfleiderer-u12000-sd"), bands.getValue("ostermann-040-0090").matchingBoardIds)
        // F76044 XM: no page at Ostermann – a band in its decor
        val bellato = bands.getValue("pfleiderer-band-f76044-xm")
        assertEquals("Pfleiderer", bellato.brand)
        assertEquals("Bellato szary (Xtreme Matt) – obrzeże w dekorze płyty (do dobrania)", bellato.name)
        assertEquals(listOf("pfleiderer-f76044-xm"), bellato.matchingBoardIds)

        // the next sync: nothing changes, no image again
        site.requests.clear()
        sync.sync("schedule")
        val again = sync.status().lastRun!!
        assertTrue(again.ok, again.message)
        assertEquals(0, again.added + again.updated + again.images)
        assertTrue(site.requests.none { "_processed_" in it || it.startsWith(OST) })
    }

    @Test
    fun `an Ostermann band is one entry for all the manufacturers`() {
        val site = Site()
        val (store, sync) = setup(site, refreshDays = 0)
        // Swiss Krono's sync has put its K101 SE with Ostermann's white band 040.0040 into the catalog
        store.applySynced(
            listOf(
                SyncedDecor("swisskrono:pb:K101_SE", "Swiss Krono", "CHIPBOARD", "K101 SE", "Biały", false, null, "swisskrono.com", id = "swiss-krono-k101-se") to null,
                SyncedDecor(
                    "ostermann:band:040.0040", "Ostermann", BuiltInBands.DECOR_TYPE, "040.0040", "Obrzeże ABS Premium biały gładki", false, null, OstermannBandSync.SOURCE,
                    board = false, band = true, bandId = "ostermann-040-0040", matchingBoardKeys = listOf("swisskrono:pb:K101_SE"),
                ) to null,
            ),
        )
        sync.sync("manual")
        fun white() = store.bandCatalog().bands.first { it.id == "ostermann-040-0040" }
        assertEquals(listOf("pfleiderer-w10100-sd", "swiss-krono-k101-se"), white().matchingBoardIds) // the same entry – both
        assertEquals(1, store.bandCatalog().bands.count { it.seriesCode == "040.0040" })
        // Ostermann no longer suggests it for W10100 SD: Swiss Krono's board keeps it, nothing withdrawn
        site.ostermann.remove("W10100 SD")
        sync.sync("manual")
        assertEquals(listOf("swiss-krono-k101-se"), white().matchingBoardIds)
        assertFalse(white().discontinued)
        assertEquals(listOf("pfleiderer-w10100-sd"), store.bandCatalog().bands.first { it.id == "pfleiderer-band-w10100-sd" }.matchingBoardIds)
    }

    @Test
    fun `failures - robots, no product page, no configurator, a decor page`() {
        val site = Site()
        val (store, sync) = setup(site)
        site.robots = "User-agent: *\nDisallow: /pl-pl/produkty/\n"
        sync.sync("manual")
        assertTrue(sync.status().lastRun!!.message!!.contains("robots.txt"))
        site.robots = REAL_ROBOTS
        site.noProduct = true
        sync.sync("manual")
        assertTrue(sync.status().lastRun!!.message!!.contains("Brak strony płyty"))
        site.noProduct = false
        site.noConfigurator = true
        sync.sync("manual")
        assertTrue(sync.status().lastRun!!.message!!.contains("Nie znaleziono dekorów"))
        assertEquals(0, store.catalog().boards.count { it.brand == "Pfleiderer" })
        assertEquals("pfleiderer", sync.status().source)
        assertEquals("CABICAD_PFLEIDERER_SYNC", sync.status().schedulerEnv)
    }

    // ---- helpers ------------------------------------------------------------------------------------------------

    private fun setup(site: Site, refreshDays: Long = 30): Pair<StoredBoardCatalogRepository, PfleidererCatalogSync> {
        val dir = Files.createTempDirectory("cabicad-pfleiderer-sync")
        val store = StoredBoardCatalogRepository(mapper, dir.toString())
        return store to PfleidererCatalogSync(
            store, site, mapper, dir.toString(), false, BASE, PRODUCT, "/pl-pl/produkty/dekory/szczegoly/", 0,
            OST, "pl_PL", 0, refreshDays,
        )
    }

    data class Decor(
        val code: String,
        val name: String,
        /** structure code → (name, HPL, MFB) */
        val structures: List<Triple<String, String, Boolean>>,
        /** "2-800-x-1-310" – the piece's size in its file name; null – only the 100 × 100 mm detail */
        val piece: String?,
        val px: Pair<Int, Int>,
    )

    /** pfleiderer.com and ostermann.eu as maps of URLs. */
    class Site : CatalogHttp {
        val requests = mutableListOf<String>()
        var robots: String? = REAL_ROBOTS
        var noProduct = false
        var noConfigurator = false
        val decors = mutableListOf(R20006, U12000, F76044, W10100, Decor("S60036", "Kamień", emptyList(), null, 10 to 10))
        /** Ostermann: board key → its page's bands. */
        val ostermann = linkedMapOf(
            "R20006 RU" to listOf(Ref("04F.1169", "Obrzeże ABS Dąb Sonoma pory drewna", "Pasujące")),
            "U12000 SD" to listOf(Ref("040.0090", "Obrzeże ABS Czarny gładki", "Pasujące")),
            "U12000 HG" to listOf(Ref("040.0090", "Obrzeże ABS Czarny gładki", "Lekka odchyłka")),
            "W10100 SD" to listOf(Ref("040.0040", "Obrzeże ABS Premium biały gładki", "Pasujące")),
        )
        private val sizes = mapOf("04F.1169" to "23 43|1 2", "040.0090" to "23|1 2", "040.0040" to "23 33 43|0,8 1 2", "04E.9297" to "23|1")

        override fun get(url: String): ByteArray? {
            requests += url
            if (url.startsWith(OST)) return ostermann(url.removePrefix(OST))?.toByteArray()
            val path = url.removePrefix(BASE)
            if (path == "/robots.txt") return robots?.toByteArray()
            if (path.startsWith("/file_pim/_processed_/")) {
                val d = decors.firstOrNull { c -> "_${c.code.lowercase()}_" in path || "_${c.code.lowercase()}-" in path } ?: return null
                return EggerCatalogSyncTests.png(d.px.first, d.px.second)
            }
            val text = when {
                path == PRODUCT -> if (noProduct) null else if (noConfigurator) "<html><body><h1>DecoBoard P2</h1></body></html>" else productPage(decors)
                path.startsWith("/pl-pl/produkty/dekory/szczegoly/") -> decors.firstOrNull { it.code.lowercase() == path.substringAfterLast('/') && it.structures.isNotEmpty() }?.let { decorPage(it) }
                else -> null
            }
            return text?.toByteArray()
        }

        private fun ostermann(path: String): String? = when {
            path == "/robots.txt" -> SwissKronoCatalogSyncTests.Ostermann.ROBOTS
            path == "/pl_PL/sitemap.xml" -> """<?xml version="1.0"?><urlset xmlns="http://www.sitemaps.org/schemas/sitemap/0.9">""" +
                (ostermann.keys.map { "/pl_PL/product/${slug(it)}" } + "/pl_PL/product/egger-h1145-st10-x" + "/pl_PL/product/pfleiderer-u12000-du-r-1-du-black")
                    .joinToString("") { "<url><loc>https://www.ostermann.test$it</loc></url>" } + "</urlset>"
            path == "/pl_PL/product/pfleiderer-u12000-du-r-1-du-black" -> SwissKronoCatalogSyncTests.Ostermann.boardPage(emptyList())
            path.startsWith("/pl_PL/product/pfleiderer-") -> ostermann.entries.firstOrNull { "/pl_PL/product/${slug(it.key)}" == path }?.let { SwissKronoCatalogSyncTests.Ostermann.boardPage(it.value) }
            path.startsWith("/pl_PL/product/") -> ostermann.values.flatten().firstOrNull { "/pl_PL/product/${SwissKronoCatalogSyncTests.Ostermann.bandSlug(it)}" == path }
                ?.let { SwissKronoCatalogSyncTests.Ostermann.bandPage(it.copy(label = sizes.getValue(it.article))) }
            else -> null
        }

        /** "pfleiderer-r20006-ru-r-4289-ru-sonoma-oak" – as Ostermann's addresses of Pfleiderer boards. */
        private fun slug(key: String) = "pfleiderer-${key.lowercase().replace(' ', '-')}-r-4289-${key.substringAfter(' ').lowercase()}-x"

        companion object {
            val R20006 = Decor("R20006", "Dąb Sonoma", listOf(Triple("RT", "Rustic Wood", false), Triple("RU", "Rustic Wood", true)), "2-800-x-1-310", 900 to 421)
            val U12000 = Decor(
                "U12000", "Czerń Wulkaniczna",
                listOf(Triple("AL", "Allegro", true), Triple("DU", "Dune", true), Triple("EM", "Exterior Matt", false), Triple("HG", "Wysoki połysk", true), Triple("SD", "Sandpearl", true)),
                "1-270-x-1-270", 500 to 500,
            )
            val F76044 = Decor("F76044", "Bellato szary", listOf(Triple("XM", "Xtreme Matt", true)), "1-270-x-1-270", 400 to 400)
            val W10100 = Decor("W10100", "Biały Porcelanowy", listOf(Triple("SD", "Sandpearl", true)), null, 400 to 400)

            fun productPage(decors: List<Decor>): String {
                val mapper = ObjectMapper()
                val config = mapOf(
                    "filters" to listOf(mapOf("name" to "availability", "options" to listOf(mapOf("value" to "stock")))),
                    "morefilters" to listOf(
                        mapOf("name" to "dicke", "type" to "nativeselect", "options" to listOf(8, 10, 12, 13, 16, 18, 19, 22, 25, 28, 30, 32, 38)),
                        mapOf("name" to "format", "options" to listOf("2.800 x 2.100", "4.100 x 2.100")),
                        mapOf("name" to "decor", "type" to "decorselect", "options" to decors.mapIndexed { i, d ->
                            mapOf("value" to 24000 + i, "data" to mapOf("title" to d.code, "subtitle" to d.name, "image_src" to "/file_pim/_processed_/a/0/csm_${d.code.lowercase()}-detail-100-x-100-mm_1.jpg"))
                        }),
                        mapOf("name" to "struktur", "options" to listOf("CE", "DU", "FL", "HG", "MP", "NW", "RO", "RU", "SD", "SE", "VV").map { mapOf("value" to it, "title" to "<b>$it</b>") }),
                    ),
                    "layout" to "edge",
                )
                return """<!DOCTYPE html><html lang="pl"><head><title>DecoBoard P2</title></head><body><main><h1 class="product__title">DecoBoard P2</h1>
                    <div id="epf"></div><script>
                    window.EPF_KUNDENPORTAL = false; window.EPF_CONFIG = ${mapper.writeValueAsString(config).replace("ą", "\\u0105")};
                    window.EPF_INITIAL = {"entities":[{"type":"productcombo","title_d":"F70015"}],"total":4296,"start":0};
                    window.EPF_PAGINATION_API = "/pl-pl/?type=1678";</script></main></body></html>"""
            }

            fun decorPage(d: Decor): String {
                val rows = d.structures.joinToString("") { (code, name, mfb) ->
                    """<tr><th><a href="https://www.pfleiderer.com/pl-pl/produkty/struktury/szczegoly/${code.lowercase()}"><b>$code</b> $name</a></th><!-- c -->""" +
                        """<td><span class="dot" aria-label="yes">⏺</span></td>""" +
                        (if (mfb) """<td><span class="dot" aria-label="yes">⏺</span></td>""" else """<td><span aria-label="no">&nbsp;</span></td>""") +
                        """<td><span aria-label="no">&nbsp;</span></td></tr>"""
                }
                val im = "im00${d.code.drop(1)}"
                val piece = d.piece?.let {
                    """<div class="global-simple-slider__slider-item "><a class="product-header--lightbox-link lightbox" href="/file_pim/_processed_/b/2/csm_IM_${d.code.lowercase()}_049dd20a0d.jpg"><figure class="sal-figure"><picture>
                        <img class="img-responsive" src="/file_pim/_processed_/5/f/csm_${d.code.lowercase()}-decor-detail-$it-mm-${im}_45.jpg" alt=""></picture></figure>
                        <a class="file-download" target="_blank" href="/file_pim/Dekorbild/${d.code.lowercase()}-decor-detail-$it-mm-$im.jpg"><span class="file-name">Fragment dekoru ${it.replace('-', '.')} mm</span></a></a></div>"""
                } ?: ""
                val detail = """<div class="global-simple-slider__slider-item "><a class="product-header--lightbox-link lightbox" href="/file_pim/_processed_/b/c/csm_${d.code.lowercase()}-detail-100-x-100-mm-${im}_88.jpg"><img src="/file_pim/_processed_/b/c/x_${d.code.lowercase()}_.jpg"></a></div>"""
                return """<!DOCTYPE html><html lang="pl"><head><title>${d.name}</title></head><body><header class="container product-detail"><div class="global-product-header product">
                    <div class="product-header__slider global-simple-slider"><div class="global-simple-slider__slider-track">$piece$detail</div></div>
                    <h1 class="product__title">${d.name} ${d.code}</h1></div></header><main>
                    <table><tbody><tr><td>Polska</td><td><a href="https://www.pfleiderer.com/pl-pl/produkty/dekory/szczegoly/${d.code.lowercase()}">polski</a></td></tr></tbody></table>
                    <h2>Dostępność</h2><p>Ten dekor jest dostępny w następujących strukturach powierzchni i grupach produktów:</p>
                    <table><thead><tr><th>Struktura</th><th>Laminat wysokociśnieniowy (HPL)</th><th>Płyta melaminowana (MFB)</th><th>Płyta kompaktowa</th></tr></thead><tbody>$rows</tbody></table>
                    </main></body></html>"""
            }
        }
    }

    companion object {
        const val BASE = "https://www.pfleiderer.test"
        const val OST = "https://www.ostermann.test"
        const val PRODUCT = "/pl-pl/produkty/plyty-powlekane/szczegoly/decoboard-p2"
        val REAL_ROBOTS = """
            Sitemap: https://www.pfleiderer.com/sitemap.xml

            User-agent: MJ12bot
            Disallow: /

            User-agent: *
            Disallow: /typo3/
            Disallow: /*type=13*
            Disallow: /*tx_salbase9_search*
            Disallow: /en/*
            Disallow: /assets/*
            Disallow: /ix_pim_assets/*
            Disallow: /file_pim/Dekorbild/*
        """.trimIndent()
    }
}
