package pl.cabicad.backend

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.SerializationFeature
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import org.junit.jupiter.api.Test
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The sync of the board catalog with kronospan.com – on pages built like the real ones (pl_PL), without the network. */
class KronospanCatalogSyncTests {
    private val mapper = ObjectMapper().registerKotlinModule().registerModule(JavaTimeModule())
        .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)

    // ---- pages --------------------------------------------------------------------------------------------------

    @Test
    fun `decor page - code, name, patterns and grain, the image, the products with thicknesses and roll widths`() {
        val decor = KronospanPages.decor(Site.decorPage(K688), "K688", "$BASE/pl_PL/decors/view/kronodesign/standard/K688/")
        assertNotNull(decor)
        assertEquals("K688", decor.code)
        assertEquals("Natural Canella Oak", decor.name)
        assertEquals(listOf("Dąb"), decor.patterns) // "Beżowy" is a colour (mr=210-…)
        assertTrue(decor.grainMatters)
        assertEquals("$BASE/public/thumbs/960x0/decors/kronodesign/K/K688_960x0_fit_478b24840a.jpg", decor.image)
        val pb = decor.products.first { it.id == 1 }
        assertEquals(listOf("PW"), pb.textures)
        assertEquals(listOf(8.0, 10.0, 12.0, 16.0, 18.0, 19.0, 22.0, 25.0, 28.0, 38.0), pb.thicknesses)
        assertEquals(listOf("2800x2070"), pb.rows)
        // MDF: only the columns with a mark (30 mm has none)
        assertEquals(listOf(8.0, 18.0, 38.0), decor.products.first { it.id == 2 }.thicknesses)
        val band = decor.products.first { it.id == KronospanPages.EDGING }
        assertEquals(listOf(1.0, 1.3, 2.0), band.thicknesses)
        assertEquals(listOf("23", "43"), band.rows)
        assertEquals(listOf(1, 2, 8, 15), decor.products.map { it.id })
        assertEquals("/pl_PL/products/view/kronodesign/p-yty-laminowane/p-yta-wiorowa-laminowana-mf-pb/p-yta-wiorowa-laminowana-mf-pb-1/", decor.productPages[1])
        assertNull(KronospanPages.decor("<html><body><p>404</p></body></html>", "K1", BASE))
    }

    @Test
    fun `grain - woods and other patterns yes, plain colours, concrete and stone no`() {
        assertTrue(KronospanPages.grain(listOf("Orzech")))
        assertTrue(KronospanPages.grain(listOf("Inne")))
        assertFalse(KronospanPages.grain(emptyList()))
        assertFalse(KronospanPages.grain(listOf("Beton")))
        assertFalse(KronospanPages.grain(listOf("Kamień")))
    }

    @Test
    fun `listing - the decors of a product once per code, only the locale's decor pages`() {
        val html = Site.listingPage(listOf(K688, K164, K164.copy(collection = "color"), K349)) +
            """<a href="/en_IT/decors/view/kronodesign/standard/K001/" title="K001 PE X" class="see_more prod_sim_deco">x</a>"""
        val listed = KronospanPages.listing(html, "$BASE/pl_PL/products/view/x-1/", "pl_PL")
        assertEquals(listOf("K688", "K164", "K349"), listed.map { it.code })
        assertEquals("/pl_PL/decors/view/kronodesign/trend-designing-reality/K164/", listed[1].path)
        assertEquals("K164 PD;PE Anthracite", listed[1].title)
    }

    // ---- the sync -----------------------------------------------------------------------------------------------

    @Test
    fun `first sync - chipboard and MDF per texture with the thicknesses, bands matched to the boards, one texture per decor`() {
        val site = Site()
        val (store, sync) = setup(site)
        sync.sync("manual")
        val run = sync.status().lastRun!!
        assertTrue(run.ok, run.message)
        assertEquals(4, run.found) // K688, K164, K349 (chipboard / MDF / bands), AL01 (a band only)
        // K688 PW: chipboard + MDF; K164 PD, PE: chipboard + MDF + HDF PE; K349 RT: chipboard
        assertEquals(8, run.added)
        assertEquals(4, run.bandsAdded) // K688 PW, K164 PD + PE (of its 4 band textures – those of its boards), AL01 (no texture)
        assertEquals(4, run.images)

        val boards = store.catalog().boards.filter { it.brand == "Kronospan" }.associateBy { it.id }
        assertEquals(
            setOf("kronospan-k688-pw", "kronospan-mdf-k688-pw", "kronospan-k164-pd", "kronospan-k164-pe", "kronospan-mdf-k164-pd", "kronospan-mdf-k164-pe", "kronospan-hdf-k164-pe", "kronospan-k349-rt"),
            boards.keys,
        )
        val k688 = boards.getValue("kronospan-k688-pw")
        assertEquals("CHIPBOARD", k688.type)
        assertEquals("K688 PW", k688.seriesCode)
        assertEquals("Natural Canella Oak", k688.name)
        assertTrue(k688.grainMatters)
        assertEquals(listOf(8.0, 10.0, 12.0, 16.0, 18.0, 19.0, 22.0, 25.0, 28.0, 38.0), k688.thicknesses)
        assertEquals("kronospan", k688.managed)
        // the image 960 × 1440 → 1200 mm wide, 1800 mm high (texture-width-mm)
        assertEquals(TextureSize(1200.0, 1800.0), k688.textureSize)
        assertEquals("MDF", boards.getValue("kronospan-mdf-k688-pw").type)
        assertEquals(listOf(8.0, 18.0, 38.0), boards.getValue("kronospan-mdf-k688-pw").thicknesses)
        assertEquals(listOf(3.0), boards.getValue("kronospan-hdf-k164-pe").thicknesses)
        assertEquals("HDF", boards.getValue("kronospan-hdf-k164-pe").type)
        assertFalse(boards.getValue("kronospan-k164-pd").grainMatters) // a plain colour
        assertFalse(boards.getValue("kronospan-k349-rt").grainMatters) // concrete
        // one texture file per decor (the chipboard, the MDF and the band share it)
        assertEquals(boards.getValue("kronospan-k688-pw").textureUrl, boards.getValue("kronospan-mdf-k688-pw").textureUrl)
        val textures = Files.list(dataDir(store).resolve("board-textures")).use { it.toList() }
        assertEquals(4, textures.size)

        val bands = store.bandCatalog().bands.filter { it.brand == "Kronospan" }.associateBy { it.id }
        assertEquals(setOf("kronospan-band-k688-pw", "kronospan-band-k164-pd", "kronospan-band-k164-pe", "kronospan-band-al01"), bands.keys)
        val band = bands.getValue("kronospan-band-k688-pw")
        assertEquals(listOf(1.0, 1.3, 2.0), band.thicknesses)
        assertEquals(listOf(23.0, 43.0), band.widths)
        assertEquals(listOf("kronospan-k688-pw", "kronospan-mdf-k688-pw"), band.matchingBoardIds)
        assertEquals(k688.textureUrl, band.textureUrl)
        assertEquals(BuiltInBands.DECOR_TYPE, band.type)
        assertEquals(listOf("kronospan-k164-pe", "kronospan-mdf-k164-pe", "kronospan-hdf-k164-pe"), bands.getValue("kronospan-band-k164-pe").matchingBoardIds)
        assertEquals(emptyList<String>(), bands.getValue("kronospan-band-al01").matchingBoardIds)
        assertEquals("AL01", bands.getValue("kronospan-band-al01").seriesCode)
        assertEquals("Brushed Aluminium", bands.getValue("kronospan-band-al01").name)

        // only the locale's pages, robots.txt first, one image per decor
        assertEquals("$BASE/robots.txt", site.requests.first())
        assertTrue(site.requests.none { "/en_" in it })
        assertEquals(4, site.requests.count { "/thumbs/960x0/" in it })

        // the next sync: nothing changes, no image again
        site.requests.clear()
        sync.sync("schedule")
        val again = sync.status().lastRun!!
        assertTrue(again.ok, again.message)
        assertEquals(0, again.added + again.updated + again.bandsAdded + again.bandsUpdated)
        assertEquals(8, again.unchanged)
        assertEquals(0, again.images)
        assertTrue(site.requests.none { "/thumbs/" in it })
    }

    @Test
    fun `changes - a thickness withdrawn, an MDF gone, a new texture takes the decor's image, a decor gone`() {
        val site = Site()
        val (store, sync) = setup(site)
        sync.sync("manual")
        // K688: 38 mm no more in chipboard, no MDF any more; K164 gets a new chipboard texture (BS); K349 gone
        site.decors[0] = K688.copy(pbMarks = "○○○○●○○○○ ", mdf = false)
        site.decors[1] = K164.copy(pbTextures = "PD;PE;BS", mdfTextures = "PD;PE")
        site.decors.removeAt(2)
        site.requests.clear()
        sync.sync("manual")
        val run = sync.status().lastRun!!
        assertTrue(run.ok, run.message)
        val boards = store.catalog().boards.associateBy { it.id }
        val k688 = boards.getValue("kronospan-k688-pw")
        assertEquals(listOf(38.0), k688.discontinuedThicknesses)
        assertFalse(38.0 in k688.thicknesses)
        assertTrue(boards.getValue("kronospan-mdf-k688-pw").discontinued)
        assertTrue(boards.getValue("kronospan-k349-rt").discontinued)
        assertEquals(2, run.discontinued)
        val bs = boards.getValue("kronospan-k164-bs")
        assertEquals(boards.getValue("kronospan-k164-pd").textureUrl, bs.textureUrl) // no download for it
        assertEquals(0, run.images)
        assertEquals(1, run.added)
    }

    @Test
    fun `failures - an unreadable decor keeps its boards, robots, no lists of decors`() {
        val site = Site()
        val (store, sync) = setup(site)
        sync.sync("manual")
        site.broken += "K688"
        sync.sync("manual")
        val run = sync.status().lastRun!!
        assertTrue(run.ok) // 1 of 4 failed – within max(5, 10 %)
        assertEquals(1, run.failed)
        assertEquals(0, run.discontinued + run.bandsDiscontinued)
        assertFalse(store.catalog().boards.first { it.id == "kronospan-mdf-k688-pw" }.discontinued)
        assertTrue(run.errors.single().startsWith("K688"))

        site.robots = "User-agent: *\nDisallow: /pl_PL/decors/\n"
        sync.sync("manual")
        assertTrue(sync.status().lastRun!!.message!!.contains("robots.txt"))

        site.robots = null
        site.noSitemap = true
        sync.sync("manual")
        assertTrue(sync.status().lastRun!!.message!!.contains("mapy strony"))
        site.noSitemap = false
        site.noProducts = true
        sync.sync("manual")
        assertTrue(sync.status().lastRun!!.message!!.contains("list dekorów"))
        assertEquals("kronospan", sync.status().source)
        assertEquals("CABICAD_KRONOSPAN_SYNC", sync.status().schedulerEnv)
    }

    // ---- helpers ------------------------------------------------------------------------------------------------

    private val dirs = mutableMapOf<StoredBoardCatalogRepository, java.nio.file.Path>()

    private fun setup(site: Site): Pair<StoredBoardCatalogRepository, KronospanCatalogSync> {
        val dir = Files.createTempDirectory("cabicad-kronospan-sync")
        val store = StoredBoardCatalogRepository(mapper, dir.toString())
        dirs[store] = dir
        return store to KronospanCatalogSync(store, site, mapper, dir.toString(), false, BASE, "pl_PL", 0, 1200.0)
    }

    private fun dataDir(store: StoredBoardCatalogRepository) = dirs.getValue(store)

    /** A decor of the test site: what its page shows (marks: one character per thickness column, ' ' = none). */
    data class Decor(
        val code: String,
        val name: String,
        val collection: String,
        val colour: String,
        val pattern: String?,
        val pbTextures: String? = null,
        val pbMarks: String = "○○○○●○○○○○",
        val mdf: Boolean = true,
        val mdfTextures: String? = null,
        val hdfTextures: String? = null,
        val bandTextures: String? = null,
    )

    /** kronospan.com as a map of URLs: robots.txt, the HTML sitemap, the products' lists, the decor pages, the images. */
    class Site : CatalogHttp {
        val requests = mutableListOf<String>()
        var robots: String? = "User-agent: *\nDisallow: /cgi-bin/\nDisallow: /kpl-archive/\n"
        var noSitemap = false
        var noProducts = false
        val broken = mutableSetOf<String>()
        val decors = mutableListOf(K688, K164, K349, AL01)

        override fun get(url: String): ByteArray? {
            requests += url
            val path = url.removePrefix(BASE)
            if (path == "/robots.txt") return robots?.toByteArray()
            if (path.startsWith("/public/thumbs/960x0/")) return EggerCatalogSyncTests.png(960, 1440)
            val text = when {
                path == "/pl_PL/sitemap/" -> if (noSitemap) null else sitemapPage(noProducts)
                path == PB_PAGE -> listingPage(decors.filter { it.pbTextures != null })
                path == MDF_PAGE -> listingPage(decors.filter { it.mdf && (it.mdfTextures ?: it.pbTextures) != null })
                path == HDF_PAGE -> listingPage(decors.filter { it.hdfTextures != null })
                path == EDGE_PAGE -> if (noProducts) null else listingPage(decors.filter { it.bandTextures != null })
                path.startsWith("/pl_PL/decors/view/") -> {
                    val code = path.trimEnd('/').substringAfterLast('/')
                    if (code in broken) throw CatalogHttpException("HTTP 500")
                    decors.firstOrNull { it.code == code }?.let { decorPage(it) }
                }
                else -> null
            }
            return text?.toByteArray()
        }

        companion object {
            const val PB_PAGE = "/pl_PL/products/view/kronodesign/p-yty-laminowane/p-yta-wiorowa-laminowana-mf-pb/p-yta-wiorowa-laminowana-mf-pb-1/"
            const val MDF_PAGE = "/pl_PL/products/view/kronodesign/p-yty-laminowane/p-yty-laminowane-mdf-mf-mdf/p-yty-laminowane-mdf-mf-mdf-2/"
            const val HDF_PAGE = "/pl_PL/products/view/kronodesign/lhdf/lhdf-13/"
            const val EDGE_PAGE = "/pl_PL/products/view/kronodesign/okleiny-kraw-dzi/okleiny-kraw-dzi-15/"
            const val HPL_PAGE = "/pl_PL/products/view/kronodesign/hpl/hpl-standard/hpl-standard-8/"

            /** The HTML sitemap: the menus link the HDF and the edge band products directly (chipboard / MDF – by category). */
            fun sitemapPage(noProducts: Boolean) = """<!DOCTYPE html><html><body><div class="sitemap">
                <a href="$BASE/pl_PL/products/by_category/kronodesign/p-yty-laminowane/">Płyty laminowane</a>
                ${if (noProducts) "" else """<a href="https://www.kronospan.test$HDF_PAGE">LHDF</a><a href="$BASE$EDGE_PAGE">Okleiny krawędzi</a>"""}
                <a href="$BASE/en_IT/products/view/kronodesign/edgebanding/edgebanding-15/">EN</a>
                <a href="https://other.test/pl_PL/products/view/kronodesign/x/x-1/">obcy</a>
                </div></body></html>"""

            fun listingPage(decors: List<Decor>) = """<!DOCTYPE html><html><body><div class="similar-decors">""" + decors.joinToString("") { d ->
                val textures = d.pbTextures ?: d.hdfTextures ?: d.bandTextures ?: ""
                """<a href="/pl_PL/decors/view/kronodesign/${d.collection}/${d.code}/"
                       title="${d.code} $textures ${d.name}"
                       class="see_more prod_sim_deco">
                    <figure><img alt="1" height="360" src="/public/thumbs/360x360/decors/kronodesign/K/${d.code}_360x360_crop_478b24840a.jpg" width="360"/>
                    <div class="product-button-class"><button class="download-prod-btn custom-download" data-image="decors/kronodesign/K/${d.code}.jpg" data-name="${d.code} ${d.name}"></button></div></figure>
                    <h5 class="decor-heading"><span>${d.code}</span><span class="is-deco-name">$textures</span><span>${d.name}</span></h5></a>"""
            } + "</div></body></html>"

            private fun row(product: String, href: String, textures: String, header: List<String>, rows: List<Pair<String, String>>, code: String, name: String): String {
                val spans = textures.split(';').joinToString(" ") { "<span> $it; </span>" }.replace("; </span>", " </span>")
                val cells = header.joinToString("") { """<td class="top-th">$it</td>""" }
                val body = rows.joinToString("") { (label, marks) ->
                    """<tr><td class="left-th">$label</td>""" + marks.map { m -> if (m == ' ') "<td>\n</td>" else """<td><div style="text-align: center;">&#${if (m == '●') 9679 else 9675};</div></td>""" }.joinToString("") + "</tr>"
                }
                return """<div class="row product-options-deco"><div class="deco-prod-left-section"><div class="deco-prod-name">
                    $code $spans $name</div></div><div class="deco-prod-info-section"><div class="deco-prod-title"><a href="$href"><h4>$product</h4></a><p>…</p></div>
                    <div class="spec-table"><table><tbody><tr><td class="left-th">&nbsp;</td><td colspan="${header.size}">Grubość(mm)</td></tr>
                    <tr><td class="left-th">Format(mm)</td>$cells</tr>$body</tbody></table>
                    <table><tr class="table_footer"><td class="left-legend">Dostępność</td><td class="legend"><div class="legend-elem">&#9679; Dostępne w magazynie</div><div class="legend-elem">&#9675; Dostępne na życzenie</div></td></tr></table></div></div></div>"""
            }

            fun decorPage(d: Decor): String {
                val rows = buildList {
                    d.pbTextures?.let { add(row("Płyta wiórowa laminowana (MF PB)", PB_PAGE, it, listOf("8", "10", "12", "16", "18", "19", "22", "25", "28", "38"), listOf("2800x2070" to d.pbMarks), d.code, d.name)) }
                    if (d.mdf) (d.mdfTextures ?: d.pbTextures)?.let {
                        add(row("Płyty laminowane MDF (MF MDF)", MDF_PAGE, it, listOf("8", "10", "12", "16", "18", "22", "25", "28", "30", "38"), listOf("2800x2070" to "●   ○    ○"), d.code, d.name))
                    }
                    d.pbTextures?.let { add(row("HPL Standard", HPL_PAGE, it, listOf("0.8"), listOf("3050x1320" to "●"), d.code, d.name)) }
                    d.hdfTextures?.let { add(row("LHDF", HDF_PAGE, it, listOf("3"), listOf("2800x2070" to "○"), d.code, d.name)) }
                    d.bandTextures?.let { add(row("Okleiny krawędzi", EDGE_PAGE, it, listOf("1.3", "2", "1"), listOf("23" to "●○●", "43" to "  ○"), d.code, d.name)) }
                }
                val pattern = d.pattern?.let { """<li><a href="/pl_PL/decors/by_collection/kronodesign/?mr=213-3" target="_blank" title="$it">$it</a></li>""" } ?: ""
                return """<!DOCTYPE html><html><head><title>${d.code} ${d.name} - Kronospan</title></head><body>
                    <div class="breadcrumbs row"><a href="/pl_PL/decors">Dekory</a> / <a class="current" href="javascript:;">${d.code} ${d.name}</a></div>
                    <div class="scrollable_content decor-page"><h2 class="deco-title">
                    ${d.code}
                    ${d.name}
                    </h2><div class="content"><div class="main_image "><div class="row img_wrap"><div class="col-md-8 bigger-section ">
                    <div class="product-button-class"><button class="add-prod-btn"
                    href="/public/thumbs/960x0/decors/kronodesign/K/${d.code}_960x0_fit_478b24840a.jpg"><img src="/public/krono/img/icons/add.png" alt="zoom"></button></div>
                    <div class="zoom-gallery"><a href="#"><img alt="1" src="/public/thumbs/915x0/decors/kronodesign/K/${d.code}_915x0_fit_478b24840a.jpg" width="915"/></a></div>
                    </div></div></div>
                    <div class="row deco-specs"><div class="col-md-12 deco-group"><span class="first-spec">Rodzaj wzoru</span><span class="second-spec">
                    <li><a href="/pl_PL/decors/by_collection/kronodesign/?mr=210-15" target="_blank" title="${d.colour}">${d.colour}</a></li>$pattern</span></div>
                    <div class="col-md-12 deco-group"><span class="first-spec">Faktura</span><span class="second-spec"><li><a href="/pl_PL/textures/PW/">PW Pure Wood</a></li></span></div></div>
                    </div><div class="row product-components desktop-view-tabs"><div class="tab-content col-12"><div id="menu0" class="tab-pane fade "><div id="accordion">
                    ${rows.joinToString("")}
                    </div></div><div id="menu1" class="tab-pane fade"><a href="/pl_PL/decors/view/kronodesign/standard/5529/" title="5529 PE Oregon" class="see_more prod_sim_deco">x</a></div></div></div></div></body></html>"""
            }
        }
    }

    companion object {
        const val BASE = "https://kronospan.test"
        val K688 = Decor("K688", "Natural Canella Oak", "standard", "Beżowy", "Dąb", pbTextures = "PW", bandTextures = "PW")
        val K164 = Decor("K164", "Anthracite", "trend-designing-reality", "Szary", null, pbTextures = "PD;PE", hdfTextures = "PE", bandTextures = "AG;PD;PE;UM")
        val K349 = Decor("K349", "Silk Flow", "standard", "Biały", "Beton", pbTextures = "RT", mdf = false)
        val AL01 = Decor("AL01", "Brushed Aluminium", "metal", "Szary", null, mdf = false, bandTextures = "") // no texture code on the site
    }
}
