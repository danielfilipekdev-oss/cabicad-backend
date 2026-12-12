package pl.cabicad.backend

import org.springframework.http.ResponseEntity
import org.springframework.stereotype.Component
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import java.time.Instant

/**
 * Catalog of edge bands (okleiny krawędzi / obrzeża) for the frontend's band picker – the same tree as the boards:
 * type → brand → concrete band. A band decides the look of the banded edges (texture), the thicknesses it comes in
 * and the widths of the roll. `matchingBoardIds` links a band to the boards of the same decor – the picker offers them
 * first ("pasujące do płyty").
 *
 * The built-in bands ([BuiltInBands.BASE] – "Bazowe", the colours of the system boards) + the manufacturers' bands
 * kept with the boards ([StoredBoardCatalogRepository], `<data-dir>/board-catalog.json`) by the syncs: egger.com
 * ([EggerCatalogSync] – every decor Egger makes as an edge band; Egger does not publish the material, thicknesses nor
 * roll widths on its decor pages – the bands have none, entered by hand) and kronospan.com ([KronospanCatalogSync] – a
 * band per decor and texture with the thicknesses and roll widths offered); type [BuiltInBands.DECOR_TYPE].
 */

/** One concrete edge band = a leaf of the picker tree. */
data class EdgeBandModel(
    val id: String,
    /** Brand / manufacturer of the band (Egger, Kronospan). */
    val brand: String,
    /** Id of the band type ([EdgeBandCatalog.types]). */
    val type: String,
    /** Decor code, e.g. "H1145 ST10". */
    val seriesCode: String,
    val name: String,
    /** Image of the decor (its pattern / grain runs along the image height), or null = plain colour. */
    val textureUrl: String?,
    /** Real size [mm] of the image. */
    val textureSize: TextureSize?,
    /** The decor has a grain / pattern direction – it is laid along the edge. */
    val grainMatters: Boolean,
    /** Available thicknesses [mm] as the manufacturer gives them; empty = not known – any thickness entered by hand. */
    val thicknesses: List<Double>,
    /** Widths [mm] of the rolls; empty = not known. */
    val widths: List<Double>,
    /** Average colour (CSS hex). */
    val color: String,
    /** Ids of the boards ([BoardModel.id]) the band matches (same decor). */
    val matchingBoardIds: List<String>,
    val source: String? = null,
    val updatedAt: Instant? = null,
    /** Kept by the sync with the manufacturer's site ("egger"). */
    val managed: String? = null,
    /** Gone from the manufacturer's offer – kept for the furniture that use it. */
    val discontinued: Boolean = false,
    /** Thicknesses the manufacturer gave before and does not any more. */
    val discontinuedThicknesses: List<Double> = emptyList(),
    /** The thickness a band gets when chosen (the built-in ones). */
    val defaultThickness: Double? = null,
)

data class EdgeBandCatalog(
    /** Band types – 1st level of the tree ([BoardType] has the same shape: id + name). */
    val types: List<BoardType>,
    val bands: List<EdgeBandModel>,
)

object BuiltInBands {
    /** The manufacturer's band in a decor – the material is not published (Egger: ABS, PP or PMMA). */
    const val DECOR_TYPE = "DECOR"
    /** The built-in bands in the colours of the system boards. */
    const val SYSTEM_TYPE = "SYSTEM"

    val TYPES = listOf(BoardType(SYSTEM_TYPE, "Obrzeża systemowe"), BoardType(DECOR_TYPE, "Obrzeże w dekorze"))

    private fun base(id: String, code: String, name: String, color: String, board: String) =
        EdgeBandModel(id, RAW_BRAND, SYSTEM_TYPE, code, name, null, null, false, emptyList(), emptyList(), color, listOf(board), defaultThickness = 0.8)

    /** "Bazowe": the bands of the system boards' colours (any thickness / width). */
    val BASE = listOf(
        base("band-white", "OB-BI", "Obrzeże białe", "#f3f2ee", "system-white"),
        base("band-brown", "OB-BR", "Obrzeże brązowe", "#6b4a31", "system-brown"),
        base("band-black", "OB-CZ", "Obrzeże czarne", "#222222", "system-black"),
        base("band-light-brown", "OB-JB", "Obrzeże jasnobrązowe", "#b28a63", "system-light-brown"),
    )
}

interface EdgeBandCatalogRepository {
    fun catalog(): EdgeBandCatalog

    fun findBand(id: String): EdgeBandModel? = catalog().bands.find { it.id == id }
}

/** The edge bands of [StoredBoardCatalogRepository] (one file with the boards – the sync writes both). */
@Component
class StoredEdgeBandCatalogRepository(private val store: StoredBoardCatalogRepository) : EdgeBandCatalogRepository {
    override fun catalog(): EdgeBandCatalog = store.bandCatalog()

    override fun findBand(id: String): EdgeBandModel? = store.findBand(id)
}

/**
 * Edge band catalog API: `GET /api/edge-bands/catalog`, `GET /api/edge-bands/{id}/texture` (made by the sync, or the
 * manufacturer's image through [TextureProxy]), `GET /api/edge-bands/{id}/thumbnail` ([Thumbnails]).
 */
@RestController
@RequestMapping("/api/edge-bands")
class EdgeBandCatalogController(
    private val repository: EdgeBandCatalogRepository,
    private val store: StoredBoardCatalogRepository,
    private val textures: TextureProxy,
    private val thumbnails: Thumbnails,
) {
    @GetMapping("/catalog")
    fun catalog(): EdgeBandCatalog = repository.catalog()

    @GetMapping("/{id}/texture")
    fun texture(@PathVariable id: String): ResponseEntity<ByteArray> =
        textures.serveTexture(repository.findBand(id)?.textureUrl) { store.bandTextureBytes(id) }

    @GetMapping("/{id}/thumbnail")
    fun thumbnail(@PathVariable id: String): ResponseEntity<ByteArray> =
        thumbnails.serve(repository.findBand(id)?.textureUrl) { store.bandTextureBytes(id) }
}
