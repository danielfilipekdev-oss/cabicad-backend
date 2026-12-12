package pl.cabicad.backend

import java.time.Instant

/**
 * Catalog of furniture boards (płyty meblowe) the frontend offers in its board picker
 * (tree: type → brand → concrete board). A board decides the look of the board faces (texture),
 * whether the grain direction matters and which thicknesses can be chosen.
 *
 * The types and the raw boards are built in ([BuiltInBoards]); the decors come only from the manufacturers – kept on
 * the disk ([StoredBoardCatalogRepository], `<data-dir>/board-catalog.json` + the texture images) by the syncs with
 * egger.com ([EggerCatalogSync]), kronospan.com ([KronospanCatalogSync] – chipboard, MDF and HDF with the
 * thicknesses offered) and swisskrono.com ([SwissKronoCatalogSync] – laminated chipboard per decor and structure);
 * they are not edited by hand. Before the first sync – the Egger decors of [BuiltInBoards.SEED].
 */

/** Board type = 1st level of the picker tree, e.g. chipboard, MDF, HDF. */
data class BoardType(
    /** Stable id, referenced by [BoardModel.type]. */
    val id: String,
    /** Display name. */
    val name: String,
)

/** Real size [mm] of the area shown by the texture image (width × height of the image). */
data class TextureSize(val width: Double, val height: Double)

/** One concrete board of a manufacturer = a leaf of the picker tree. */
data class BoardModel(
    /** Stable id stored on the boards of a project. */
    val id: String,
    /** Brand / manufacturer (2nd level of the tree), e.g. "Egger", or [RAW_BRAND] for raw boards. */
    val brand: String,
    /** Id of the [BoardType] (1st level of the tree). */
    val type: String,
    /** Series (decor) code of the manufacturer, e.g. "H1145 ST10" (3rd level of the tree). */
    val seriesCode: String,
    /** Decor name, e.g. "Dąb Bardolino naturalny". */
    val name: String,
    /**
     * Link to the image the texture of the board faces is generated from, or null (raw board – the
     * frontend draws its own procedural texture / plain colour). The grain / pattern of the image runs
     * along its HEIGHT (vertical). Served to the browser through `GET /api/boards/{id}/texture`.
     * `local:<file>` = an image uploaded to the catalog (kept in `<data-dir>/board-textures/`; the name changes with
     * the image, so the frontend can add it to the URL to get a new image past the caches).
     */
    val textureUrl: String?,
    /** Real size of the image [mm] (texture scale), or null when there is no image. */
    val textureSize: TextureSize?,
    /** Does the grain direction (kierunek usłojenia) matter – false = the direction cannot be changed. */
    val grainMatters: Boolean,
    /**
     * Available thicknesses [mm] as the manufacturer gives them; empty = not known (Egger does not publish them on its
     * decor pages) – any thickness, entered by hand.
     */
    val thicknesses: List<Double>,
    /** Average colour of the decor (CSS hex) – swatch / fallback while the texture loads. */
    val color: String,
    /** Where the data come from ("egger.com – synchronizacja"). */
    val source: String? = null,
    /** Last change in the catalog (null – built in, never changed). */
    val updatedAt: Instant? = null,
    /** Kept by a sync with the manufacturer's site ("egger"); null – built in (the raw boards). */
    val managed: String? = null,
    /** Gone from the manufacturer's offer (the last sync did not find it) – kept for the projects that use it. */
    val discontinued: Boolean = false,
    /**
     * Thicknesses the manufacturer gave before and does not any more [mm] – boards of the projects keep them (with a
     * warning), they are not offered for new ones.
     */
    val discontinuedThicknesses: List<Double> = emptyList(),
    /** Subgroup of the picker within the brand (the built-in boards: "Płyty systemowe", "HDF", "Surowe"); null – by type. */
    val group: String? = null,
    /** The thickness a board gets when it changes to this model from a model with fixed thicknesses (free ones only). */
    val defaultThickness: Double? = null,
)

data class BoardCatalog(
    val types: List<BoardType>,
    /** Name of the brand grouping raw boards; every type has it (with the default board inside). */
    val rawBrand: String,
    /** Board used when nothing else is chosen (raw chipboard) – selected by default in the picker. */
    val defaultBoardId: String,
    val boards: List<BoardModel>,
)

/** The group of the built-in boards (płyty bazowe: systemowe, HDF, surowe) – the first group of the picker. */
const val RAW_BRAND = "Bazowe"
const val DEFAULT_BOARD_ID = "raw-chipboard"

/** Source of the board catalog. */
interface BoardCatalogRepository {
    fun catalog(): BoardCatalog

    fun findBoard(id: String): BoardModel? = catalog().boards.find { it.id == id }
}

/**
 * The built-in part of the catalog: the board types, the raw boards and the Egger decors the catalog starts with
 * before the first sync with egger.com ([SEED] – the decors of the first versions of CabiCAD, so projects using them
 * keep working; the sync takes them over by their keys ([SEED_KEYS]) and replaces their data with egger.com's).
 */
object BuiltInBoards {
    const val GROUP_SYSTEM = "Płyty systemowe"
    const val GROUP_HDF = "HDF"
    const val GROUP_RAW = "Surowe"

    val TYPES = listOf(
        BoardType("CHIPBOARD", "Płyta wiórowa laminowana"),
        BoardType("MDF", "MDF"),
        BoardType("HDF", "HDF"),
    )

    private fun base(id: String, type: String, group: String, code: String, name: String, thicknesses: List<Double>, color: String, default: Double? = null) =
        BoardModel(
            id = id,
            brand = RAW_BRAND,
            type = type,
            seriesCode = code,
            name = name,
            textureUrl = null,
            textureSize = null,
            grainMatters = false,
            thicknesses = thicknesses,
            color = color,
            group = group,
            defaultThickness = default,
        )

    /**
     * The built-in boards ("Bazowe"): the system boards in plain colours (18 mm, any thickness), HDF 3 mm (white, raw)
     * and the raw chipboard – the default board of new furniture.
     */
    val RAW = listOf(
        base("system-white", "CHIPBOARD", GROUP_SYSTEM, "SYS-BI", "Płyta systemowa biała", emptyList(), "#f3f2ee", 18.0),
        base("system-brown", "CHIPBOARD", GROUP_SYSTEM, "SYS-BR", "Płyta systemowa brązowa", emptyList(), "#6b4a31", 18.0),
        base("system-black", "CHIPBOARD", GROUP_SYSTEM, "SYS-CZ", "Płyta systemowa czarna", emptyList(), "#222222", 18.0),
        base("system-light-brown", "CHIPBOARD", GROUP_SYSTEM, "SYS-JB", "Płyta systemowa jasnobrązowa", emptyList(), "#b28a63", 18.0),
        base("hdf-white", "HDF", GROUP_HDF, "HDF-BI", "HDF biała", listOf(3.0), "#f1f0ec"),
        base("raw-hdf", "HDF", GROUP_HDF, "HDF", "HDF surowa", listOf(3.0), "#8f6a45"),
        base(DEFAULT_BOARD_ID, "CHIPBOARD", GROUP_RAW, "PW", "Płyta wiórowa surowa", listOf(8.0, 10.0, 12.0, 16.0, 18.0, 22.0, 25.0, 28.0, 38.0), "#d8c29a"),
    )

    val SEED = listOf(
        // ---- Egger (Eurodekor) -------------------------------------------------------------------
        BoardModel(
            id = "egger-h1145-st10",
            brand = "Egger",
            type = "CHIPBOARD",
            seriesCode = "H1145 ST10",
            name = "Dąb Bardolino naturalny",
            textureUrl = "https://cdn.egger.com/img/pim/8854363537438/8854522462238/original.jpg?width=1024&srcext=png",
            textureSize = TextureSize(1300.0, 2800.0),
            grainMatters = true,
            thicknesses = emptyList(), // not published by Egger on its decor pages
            color = "#c1a385",
        ),
        BoardModel(
            id = "egger-w1000-st9",
            brand = "Egger",
            type = "CHIPBOARD",
            seriesCode = "W1000 ST9",
            name = "Biały Premium",
            textureUrl = "https://cdn.egger.com/img/pim/8854478520350/8854478553118/original.jpg?width=1024&srcext=png",
            textureSize = TextureSize(1300.0, 2800.0),
            grainMatters = false,
            thicknesses = emptyList(), // not published by Egger on its decor pages
            color = "#f9faf2",
        ),
        BoardModel(
            id = "egger-f186-st9",
            brand = "Egger",
            type = "CHIPBOARD",
            seriesCode = "F186 ST9",
            name = "Beton Chicago jasnoszary",
            textureUrl = "https://cdn.egger.com/img/pim/8854324805662/8854505521182/original.jpg?width=1024&srcext=png",
            textureSize = TextureSize(1300.0, 2800.0),
            grainMatters = false,
            thicknesses = emptyList(), // not published by Egger on its decor pages
            color = "#9a9693",
        ),
    )

    /** Sync keys of the [SEED] decors (`egger:<decor key of egger.com>`). */
    val SEED_KEYS = mapOf(
        "egger-h1145-st10" to "egger:H1145_10",
        "egger-w1000-st9" to "egger:W1000_9",
        "egger-f186-st9" to "egger:F186_9",
    )

    /** The catalog with the given decors (the manufacturers'). */
    fun catalog(decors: List<BoardModel>) = BoardCatalog(
        types = TYPES,
        rawBrand = RAW_BRAND,
        defaultBoardId = DEFAULT_BOARD_ID,
        boards = RAW + decors,
    )
}
