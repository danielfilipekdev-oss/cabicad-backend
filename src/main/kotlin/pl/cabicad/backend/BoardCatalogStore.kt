package pl.cabicad.backend

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Component
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.time.Instant
import javax.imageio.IIOImage
import javax.imageio.ImageIO
import javax.imageio.ImageWriteParam
import kotlin.math.max
import kotlin.math.roundToInt

/** A request to the catalog that breaks its rules – 400 with the message in Polish. */
class CatalogRequestException(message: String) : RuntimeException(message)

/** A change of the catalog from another computer while `cabicad.catalog.allow-remote` is off – 403. */
class CatalogForbiddenException(message: String) : RuntimeException(message)

/** One decor of the catalog as kept in `<data-dir>/board-catalog.json`. */
data class StoredBoard(
    val id: String,
    val brand: String,
    val type: String,
    val seriesCode: String,
    val name: String,
    val grainMatters: Boolean,
    /** As the manufacturer gives them; empty – not known (any thickness entered by hand). */
    val thicknesses: List<Double>,
    val color: String,
    val textureSize: TextureSize? = null,
    /** An image on the manufacturer's server (the decors before the first sync), used when there is no [textureFile]. */
    val textureUrl: String? = null,
    /** The texture made by a sync, in `<data-dir>/board-textures/` (wins over [textureUrl]). */
    val textureFile: String? = null,
    val source: String? = null,
    val updatedAt: Instant? = null,
    /** The decor's key in the manufacturer's catalog ("egger:H3332_10"). */
    val syncKey: String? = null,
    /** The manufacturer's image the texture was made from (a new one → the texture again). */
    val remoteImage: String? = null,
    /** The last full sync did not find it any more. */
    val discontinued: Boolean = false,
    /** [thicknesses] come from the manufacturer (false – not known, or an older version's typical list). */
    val thicknessesFromProducer: Boolean = false,
    /** Thicknesses the manufacturer gave before and does not any more. */
    val discontinuedThicknesses: List<Double> = emptyList(),
)

/** One edge band of the catalog (the manufacturer's band in a decor) as kept in `<data-dir>/board-catalog.json`. */
data class StoredBand(
    /** "egger-abs-h3332-st10" (the id of the earlier versions' bands – furniture using them keep them). */
    val id: String,
    val brand: String,
    val type: String,
    val seriesCode: String,
    val name: String,
    val grainMatters: Boolean,
    /** As the manufacturer gives them; empty – not known (entered by hand). */
    val thicknesses: List<Double>,
    /** Roll widths [mm]; empty – not known. */
    val widths: List<Double>,
    val color: String,
    val textureSize: TextureSize? = null,
    val textureUrl: String? = null,
    /** The decor's texture made by a sync (shared with the board of the decor). */
    val textureFile: String? = null,
    /** Boards of the same decor. */
    val matchingBoardIds: List<String> = emptyList(),
    val source: String? = null,
    val updatedAt: Instant? = null,
    val syncKey: String? = null,
    val remoteImage: String? = null,
    val discontinued: Boolean = false,
    val thicknessesFromProducer: Boolean = false,
    val discontinuedThicknesses: List<Double> = emptyList(),
)

/**
 * A board and / or an edge band of a manufacturer's catalog as a sync read it ([EggerCatalogSync] – one per decor,
 * [KronospanCatalogSync] – one per product, decor and texture).
 */
data class SyncedDecor(
    val syncKey: String,
    val brand: String,
    val type: String,
    val seriesCode: String,
    val name: String,
    val grainMatters: Boolean,
    /** The manufacturer's image of the decor (null – none). */
    val remoteImage: String?,
    val source: String,
    /** The thicknesses the manufacturer gives (null – it does not publish them: Egger's decor pages). */
    val thicknesses: List<Double>? = null,
    /** The decor comes as a decorative board / as an edge band. */
    val board: Boolean = true,
    val band: Boolean = false,
    /** The edge band's thicknesses / roll widths (null – not published). */
    val bandThicknesses: List<Double>? = null,
    val bandWidths: List<Double>? = null,
    /** Id of a new board (null – from the brand and the code: "egger-h3332-st10"); a known one keeps its id. */
    val id: String? = null,
    /** Id of a new edge band (null – "egger-abs-h3332-st10"). */
    val bandId: String? = null,
    /** The edge band's boards by their sync keys (null – the board of this decor, [syncKey]). */
    val matchingBoardKeys: List<String>? = null,
)

/** The texture made from a synced decor's image: JPG, real size [mm], average colour. */
class SyncedImage(val jpg: ByteArray, val size: TextureSize, val color: String)

enum class SyncChange { ADDED, UPDATED, UNCHANGED }

/** What a sync changed with one decor: its board / its edge band (null – the decor has none). */
data class SyncChanges(val board: SyncChange?, val band: SyncChange?)

/** Format 2: + the edge bands (format 1 – boards only; the earlier versions' bands were built in). */
data class StoredBoardCatalog(val format: Int = FORMAT, val boards: List<StoredBoard> = emptyList(), val bands: List<StoredBand> = emptyList()) {
    companion object {
        const val FORMAT = 2
    }
}

/**
 * The board catalog: the built-in types and raw boards ([BuiltInBoards]) + the manufacturers' decors kept in
 * `<data-dir>/board-catalog.json` with their textures in `<data-dir>/board-textures/` (one user, one installation:
 * a small JSON file read once, written atomically on every change). Only the sync changes it ([applySynced],
 * [markDiscontinued]) – the manufacturers are the only source; nothing is edited by hand. Before the first sync – the
 * Egger decors of [BuiltInBoards.SEED]. Decors of older versions that did not come from a manufacturer (the
 * Kronospan examples, decors added by hand in the former "Katalog płyt" window) are removed when the file is read;
 * their furniture boards are drawn with the default board. A file that cannot be read is put aside
 * (`board-catalog.json.broken-<time>`) and the catalog starts again.
 */
@Component
class StoredBoardCatalogRepository(
    private val mapper: ObjectMapper,
    @Value("\${cabicad.data-dir:./data}") dataDir: String,
) : BoardCatalogRepository {
    private val log = LoggerFactory.getLogger(javaClass)
    private val root: Path = Path.of(dataDir).toAbsolutePath().normalize()
    private val file: Path = root.resolve("board-catalog.json")
    private val texturesDir: Path = root.resolve("board-textures")
    private val lock = Any()
    @Volatile private var cached: StoredBoardCatalog? = null

    override fun catalog(): BoardCatalog = BuiltInBoards.catalog(read().boards.map { it.toModel() })

    /** The edge bands (`GET /api/edge-bands/catalog`). */
    fun bandCatalog(): EdgeBandCatalog = EdgeBandCatalog(BuiltInBands.TYPES, BuiltInBands.BASE + read().bands.map { it.toModel() })

    fun findBand(id: String): EdgeBandModel? = BuiltInBands.BASE.find { it.id == id } ?: read().bands.find { it.id == id }?.toModel()

    /** The texture of an edge band made by a sync (null – none, or a remote image). */
    fun bandTextureBytes(id: String): ByteArray? = fileBytes(read().bands.find { it.id == id }?.textureFile)

    /** The texture made by a sync (null – none, or the decor has a remote image). */
    fun textureBytes(id: String): ByteArray? = fileBytes(read().boards.find { it.id == id }?.textureFile)

    private fun fileBytes(name: String?): ByteArray? {
        name ?: return null
        val path = texturesDir.resolve(name).normalize()
        if (!path.startsWith(texturesDir) || !Files.isRegularFile(path)) return null
        return Files.readAllBytes(path)
    }

    // ---- the sync with a manufacturer's catalog (EggerCatalogSync) -----------------------------------------------

    /** The decor a sync keeps under the key (null – not yet in the catalog). */
    fun synced(syncKey: String): StoredBoard? = read().boards.find { it.syncKey == syncKey }

    /** The edge band a sync keeps under the key. */
    fun syncedBand(syncKey: String): StoredBand? = read().bands.find { it.syncKey == syncKey }

    /** The sync keys of the boards and of the edge bands starting with [prefix] ("kronospan:"). */
    fun syncedKeys(prefix: String): Set<String> = read().let { c -> (c.boards.mapNotNull { it.syncKey } + c.bands.mapNotNull { it.syncKey }).filter { it.startsWith(prefix) }.toSet() }

    /** Id of a synced decor: "egger-h3332-st10" (the decors before the first sync have the same ids). */
    fun syncedId(brand: String, seriesCode: String): String = slug("$brand-$seriesCode")

    /** Id of a synced edge band: "egger-abs-h3332-st10" (as the earlier versions' Egger bands). */
    fun syncedBandId(brand: String, seriesCode: String): String = slug("$brand-abs-$seriesCode")

    fun slug(text: String) = text.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-').take(80)

    /**
     * Puts the synced decors in the catalog in one write – as a board ([SyncedDecor.board]) and / or an edge band
     * ([SyncedDecor.band]), both with the decor's texture (one file – also for several items given the same
     * [SyncedImage]). A known one (by its key, else by its id) keeps
     * its id; its data and – when [SyncedImage] is given – its texture follow the manufacturer. Thicknesses
     * ([thicknessesOf]): a thickness the manufacturer gave before and leaves out now becomes a discontinued one
     * (boards keep it); a list the manufacturer does not publish leaves a known one as it was.
     */
    fun applySynced(items: List<Pair<SyncedDecor, SyncedImage?>>): List<SyncChanges> = synchronized(lock) {
        if (items.isEmpty()) return@synchronized emptyList()
        var boards = read().boards
        var bands = read().bands
        val replaced = mutableListOf<String>()
        // one file per image, whichever items share it (Kronospan: the chipboard, the MDF and the band of a decor)
        val saved = java.util.IdentityHashMap<SyncedImage, String>()
        val changes = items.map { (d, image) ->
            val newId = d.id ?: syncedId(d.brand, d.seriesCode)
            val newBandId = d.bandId ?: syncedBandId(d.brand, d.seriesCode)
            val oldBoard = if (d.board) boards.find { it.syncKey == d.syncKey } ?: boards.find { it.id == newId } else boards.find { it.syncKey == d.syncKey }
            val oldBand = bands.find { it.syncKey == d.syncKey } ?: bands.find { it.id == newBandId }.takeIf { d.band }
            val file = image?.let { saved.getOrPut(it) { saveTexture(oldBoard?.id ?: if (d.board) newId else newBandId, it.jpg) } }
            // a new item of a decor already in the catalog (Kronospan: its MDF appeared) – the decor's texture
            val twin = d.remoteImage?.let { r ->
                boards.firstOrNull { it.remoteImage == r && it.textureFile != null }?.let { Triple(it.textureFile!!, it.textureSize, it.color) }
                    ?: bands.firstOrNull { it.remoteImage == r && it.textureFile != null }?.let { Triple(it.textureFile!!, it.textureSize, it.color) }
            }
            var boardChange: SyncChange? = null
            var bandChange: SyncChange? = null
            if (d.board) {
                val (thicknesses, fromProducer, gone) = thicknessesOf(oldBoard?.thicknesses, oldBoard?.thicknessesFromProducer, oldBoard?.discontinuedThicknesses, d.thicknesses)
                val board = StoredBoard(
                    id = oldBoard?.id ?: newId,
                    brand = d.brand,
                    type = d.type,
                    seriesCode = d.seriesCode,
                    name = d.name,
                    grainMatters = d.grainMatters,
                    thicknesses = thicknesses,
                    color = image?.color ?: oldBoard?.color ?: oldBand?.color ?: twin?.third ?: DEFAULT_COLOR,
                    textureSize = image?.size ?: oldBoard?.textureSize ?: oldBand?.textureSize ?: twin?.second,
                    textureUrl = if (file != null) null else oldBoard?.textureUrl,
                    textureFile = file ?: oldBoard?.textureFile ?: oldBand?.textureFile ?: twin?.first,
                    source = d.source,
                    updatedAt = oldBoard?.updatedAt,
                    syncKey = d.syncKey,
                    remoteImage = d.remoteImage,
                    thicknessesFromProducer = fromProducer,
                    discontinuedThicknesses = gone,
                )
                boardChange = if (oldBoard != null && oldBoard.copy(updatedAt = null) == board.copy(updatedAt = null)) {
                    SyncChange.UNCHANGED
                } else {
                    oldBoard?.textureFile?.let { if (it != board.textureFile) replaced += it }
                    val stamped = board.copy(updatedAt = Instant.now())
                    boards = if (oldBoard == null) boards + stamped else boards.map { if (it.id == oldBoard.id) stamped else it }
                    if (oldBoard == null) SyncChange.ADDED else SyncChange.UPDATED
                }
            }
            if (d.band) {
                // a band showing a board's texture (Swiss Krono's Ostermann bands): when its board's image changed – the new one
                val retextured = image == null && twin != null && oldBand != null && oldBand.remoteImage != d.remoteImage
                val bandOld = if (retextured) oldBand!!.copy(color = twin!!.third, textureSize = twin.second, textureFile = twin.first, textureUrl = null) else oldBand
                val (thicknesses, fromProducer, gone) = thicknessesOf(oldBand?.thicknesses, oldBand?.thicknessesFromProducer, oldBand?.discontinuedThicknesses, d.bandThicknesses)
                val matching = d.matchingBoardKeys?.mapNotNull { key -> boards.find { it.syncKey == key }?.id }
                    ?: listOfNotNull(boards.find { it.syncKey == d.syncKey }?.id)
                val band = StoredBand(
                    id = oldBand?.id ?: newBandId,
                    brand = d.brand,
                    type = BuiltInBands.DECOR_TYPE,
                    seriesCode = d.seriesCode,
                    name = d.name,
                    grainMatters = d.grainMatters,
                    thicknesses = thicknesses,
                    widths = d.bandWidths ?: (if (oldBand?.thicknessesFromProducer == true) oldBand.widths else emptyList()),
                    color = image?.color ?: oldBoard?.color ?: bandOld?.color ?: twin?.third ?: DEFAULT_COLOR,
                    textureSize = image?.size ?: oldBoard?.textureSize ?: bandOld?.textureSize ?: twin?.second,
                    textureUrl = if (file != null) null else (bandOld?.textureUrl ?: oldBoard?.textureUrl),
                    textureFile = file ?: oldBoard?.textureFile ?: bandOld?.textureFile ?: twin?.first,
                    matchingBoardIds = matching,
                    source = d.source,
                    updatedAt = oldBand?.updatedAt,
                    syncKey = d.syncKey,
                    remoteImage = d.remoteImage,
                    thicknessesFromProducer = fromProducer,
                    discontinuedThicknesses = gone,
                )
                bandChange = if (oldBand != null && oldBand.copy(updatedAt = null) == band.copy(updatedAt = null)) {
                    SyncChange.UNCHANGED
                } else {
                    oldBand?.textureFile?.let { if (it != band.textureFile) replaced += it }
                    val stamped = band.copy(updatedAt = Instant.now())
                    bands = if (oldBand == null) bands + stamped else bands.map { if (it.id == oldBand.id) stamped else it }
                    if (oldBand == null) SyncChange.ADDED else SyncChange.UPDATED
                }
            }
            SyncChanges(boardChange, bandChange)
        }
        if (changes.any { it.board != null && it.board != SyncChange.UNCHANGED || it.band != null && it.band != SyncChange.UNCHANGED }) {
            write(read().copy(boards = boards, bands = bands))
        }
        // a texture file nobody uses any more (a new image of the decor)
        val used = (boards.mapNotNull { it.textureFile } + bands.mapNotNull { it.textureFile }).toSet()
        replaced.filter { it !in used }.distinct().forEach { deleteTexture(it) }
        changes
    }

    /** The synced decors (keys starting with [prefix]) a full sync did not find: marked as gone from the offer – not deleted. */
    fun markDiscontinued(prefix: String, seen: Set<String>): Int = synchronized(lock) {
        val current = read()
        var n = 0
        val boards = current.boards.map {
            val key = it.syncKey
            if (key != null && key.startsWith(prefix) && key !in seen && !it.discontinued) {
                n++
                it.copy(discontinued = true, updatedAt = Instant.now())
            } else it
        }
        if (n > 0) write(current.copy(boards = boards))
        n
    }

    /** The synced edge bands a full sync did not find (the decor gone, or without an edge band now): marked, not deleted. */
    fun markBandsDiscontinued(prefix: String, seen: Set<String>): Int = synchronized(lock) {
        val current = read()
        var n = 0
        val bands = current.bands.map {
            val key = it.syncKey
            if (key != null && key.startsWith(prefix) && key !in seen && !it.discontinued) {
                n++
                it.copy(discontinued = true, updatedAt = Instant.now())
            } else it
        }
        if (n > 0) write(current.copy(bands = bands))
        n
    }

    private fun saveTexture(id: String, jpg: ByteArray): String {
        val name = "$id-${sha256(jpg).take(12)}.jpg"
        Files.createDirectories(texturesDir)
        val tmp = texturesDir.resolve("$name.tmp")
        Files.write(tmp, jpg)
        Files.move(tmp, texturesDir.resolve(name), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        return name
    }

    private fun StoredBoard.toModel() = BoardModel(
        id = id,
        brand = brand,
        type = type,
        seriesCode = seriesCode,
        name = name,
        textureUrl = textureFile?.let { "$LOCAL_PREFIX$it" } ?: textureUrl,
        textureSize = textureSize,
        grainMatters = grainMatters,
        thicknesses = thicknesses,
        color = color,
        source = source,
        updatedAt = updatedAt,
        managed = syncKey?.substringBefore(':'),
        discontinued = discontinued,
        discontinuedThicknesses = discontinuedThicknesses,
    )

    private fun StoredBand.toModel() = EdgeBandModel(
        id = id,
        brand = brand,
        type = type,
        seriesCode = seriesCode,
        name = name,
        textureUrl = textureFile?.let { "$LOCAL_PREFIX$it" } ?: textureUrl,
        textureSize = textureSize,
        grainMatters = grainMatters,
        thicknesses = thicknesses,
        widths = widths,
        color = color,
        matchingBoardIds = matchingBoardIds,
        source = source,
        updatedAt = updatedAt,
        managed = syncKey?.substringBefore(':'),
        discontinued = discontinued,
        discontinuedThicknesses = discontinuedThicknesses,
    )

    private fun read(): StoredBoardCatalog = cached ?: synchronized(lock) {
        cached ?: load().also { cached = it }
    }

    private fun load(): StoredBoardCatalog {
        if (!Files.exists(file)) return seed()
        val stored = try {
            mapper.readValue<StoredBoardCatalog>(Files.readAllBytes(file))
        } catch (e: Exception) {
            val aside = file.resolveSibling("board-catalog.json.broken-${System.currentTimeMillis()}")
            log.warn("Nie udało się odczytać katalogu płyt {} – odłożony jako {}, katalog od nowa", file, aside, e)
            runCatching { Files.move(file, aside) }
            return seed()
        }
        val (catalog, removed) = producersOnly(stored)
        if (catalog != stored) {
            log.info("Katalog płyt: tylko dane producentów – usunięte dekory spoza synchronizacji: {}", removed.map { "${it.brand} ${it.seriesCode}" })
            write(catalog)
            removed.mapNotNull { it.textureFile }.forEach { deleteTexture(it) }
        }
        return catalog
    }

    private fun seed() = StoredBoardCatalog(
        boards = BuiltInBoards.SEED.map {
            StoredBoard(
                it.id, it.brand, it.type, it.seriesCode, it.name, it.grainMatters, it.thicknesses, it.color, it.textureSize, it.textureUrl,
                source = "egger.com", syncKey = BuiltInBoards.SEED_KEYS[it.id],
            )
        },
        bands = seedBands(),
    )

    private fun write(catalog: StoredBoardCatalog) {
        Files.createDirectories(root)
        val tmp = file.resolveSibling("board-catalog.json.tmp")
        Files.write(tmp, mapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(catalog))
        Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        cached = catalog
    }

    private fun deleteTexture(name: String) {
        val path = texturesDir.resolve(name).normalize()
        if (path.startsWith(texturesDir)) runCatching { Files.deleteIfExists(path) }
    }

    private fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    companion object {
        const val LOCAL_PREFIX = "local:"
        const val MAX_SIDE = 2048
        const val DEFAULT_COLOR = "#c8b89a"

        /**
         * The thicknesses of a synced decor / band: the manufacturer's list ([given]); a thickness of the previous list
         * from the manufacturer that is not in it any more → discontinued (one that comes back – not any more).
         * [given] null (not published): a list known from the manufacturer stays, a list that was not the
         * manufacturer's (the typical list of an older version) is dropped.
         */
        fun thicknessesOf(old: List<Double>?, oldFromProducer: Boolean?, oldGone: List<Double>?, given: List<Double>?): Triple<List<Double>, Boolean, List<Double>> {
            val wasGone = oldGone ?: emptyList()
            val known = old != null && oldFromProducer == true
            if (given == null) return if (known) Triple(old!!, true, wasGone) else Triple(emptyList(), false, wasGone)
            val now = given.map { (it * 10).roundToInt() / 10.0 }.distinct().sorted()
            val dropped = if (known) old!!.filter { it !in now } else emptyList()
            return Triple(now, true, (wasGone + dropped).filter { it !in now }.distinct().sorted())
        }

        /** The Egger bands of the earlier versions (built in then), with their sync keys – before the first sync. */
        fun seedBands(): List<StoredBand> = BuiltInBoards.SEED.map {
            StoredBand(
                id = "egger-abs-" + it.id.removePrefix("egger-"),
                brand = it.brand,
                type = BuiltInBands.DECOR_TYPE,
                seriesCode = it.seriesCode,
                name = it.name,
                grainMatters = it.grainMatters,
                thicknesses = emptyList(),
                widths = emptyList(),
                color = it.color,
                textureSize = it.textureSize,
                textureUrl = it.textureUrl,
                matchingBoardIds = listOf(it.id),
                source = "egger.com",
                syncKey = BuiltInBoards.SEED_KEYS[it.id],
            )
        }

        /**
         * Only the manufacturers' decors: the synced ones, the decors before the first sync ([BuiltInBoards.SEED] – they
         * get their sync keys); an older version's typical thicknesses (not the manufacturer's) are dropped. The rest
         * (the Kronospan examples, decors added by hand) – removed.
         */
        fun producersOnly(stored: StoredBoardCatalog): Pair<StoredBoardCatalog, List<StoredBoard>> {
            // format 1 had no bands – the earlier versions' Egger bands were built in
            val bands = if (stored.format < StoredBoardCatalog.FORMAT) seedBands() else stored.bands
            val removed = mutableListOf<StoredBoard>()
            val boards = stored.boards.mapNotNull { b ->
                val key = b.syncKey ?: BuiltInBoards.SEED_KEYS[b.id]?.takeIf { b.brand.equals("Egger", true) }
                if (key == null) {
                    removed += b
                    null
                } else {
                    b.copy(syncKey = key, thicknesses = if (b.thicknessesFromProducer) b.thicknesses else emptyList())
                }
            }
            return stored.copy(format = StoredBoardCatalog.FORMAT, boards = boards, bands = bands) to removed
        }
    }
}

/** The images of the catalog: decoding (scaled down while reading – board scans are large), turning, JPG, the average colour. */
object TextureImages {
    init {
        // the readers of the classpath (WebP – TwelveMonkeys), also when ImageIO was first used by another class loader
        ImageIO.scanForPlugins()
    }

    /** The image of a file, turned by 90° clockwise when [rotate], its longer side at most [maxSide] px. */
    fun prepare(bytes: ByteArray, rotate: Boolean, maxSide: Int): BufferedImage {
        val decoded = decode(bytes, maxSide) ?: throw CatalogRequestException("Nie da się odczytać obrazu – wybierz plik JPG albo PNG.")
        val scaled = scale(decoded, maxSide)
        return if (rotate) rotate90(scaled) else scaled
    }

    /** Width × height [px] of an image file without decoding it (null – not an image). */
    fun dimensions(bytes: ByteArray): Pair<Int, Int>? {
        val input = ImageIO.createImageInputStream(ByteArrayInputStream(bytes)) ?: return null
        input.use { stream ->
            val reader = ImageIO.getImageReaders(stream).asSequence().firstOrNull() ?: return null
            return try {
                reader.input = stream
                reader.getWidth(0) to reader.getHeight(0)
            } catch (e: Exception) {
                null
            } finally {
                reader.dispose()
            }
        }
    }

    fun jpeg(image: BufferedImage, quality: Float = 0.9f): ByteArray {
        val writer = ImageIO.getImageWritersByFormatName("jpg").next()
        val out = ByteArrayOutputStream()
        ImageIO.createImageOutputStream(out).use { stream ->
            writer.output = stream
            val params = writer.defaultWriteParam.apply {
                compressionMode = ImageWriteParam.MODE_EXPLICIT
                compressionQuality = quality
            }
            writer.write(null, IIOImage(image, null, null), params)
            writer.dispose()
        }
        return out.toByteArray()
    }

    /** The average colour (CSS hex) – the swatch of the decor and the colour while its texture loads. */
    fun averageColor(image: BufferedImage): String {
        val step = max(1, max(image.width, image.height) / 64)
        var r = 0L
        var g = 0L
        var b = 0L
        var n = 0L
        for (y in 0 until image.height step step) for (x in 0 until image.width step step) {
            val rgb = image.getRGB(x, y)
            r += (rgb shr 16) and 0xff
            g += (rgb shr 8) and 0xff
            b += rgb and 0xff
            n++
        }
        return "#%02x%02x%02x".format(r / n, g / n, b / n)
    }

    /** Decodes, reading every k-th pixel of a large image (a 10 000 px scan would not fit in the memory whole). */
    private fun decode(bytes: ByteArray, maxSide: Int): BufferedImage? {
        val input = ImageIO.createImageInputStream(ByteArrayInputStream(bytes)) ?: return null
        input.use { stream ->
            val reader = ImageIO.getImageReaders(stream).asSequence().firstOrNull() ?: return null
            try {
                reader.input = stream
                val side = max(reader.getWidth(0), reader.getHeight(0))
                val params = reader.defaultReadParam
                val k = max(1, side / (maxSide * 2))
                if (k > 1) params.setSourceSubsampling(k, k, 0, 0)
                return reader.read(0, params)
            } catch (e: Exception) {
                return null
            } finally {
                reader.dispose()
            }
        }
    }

    private fun scale(image: BufferedImage, maxSide: Int): BufferedImage {
        val side = max(image.width, image.height)
        val f = if (side > maxSide) maxSide.toDouble() / side else 1.0
        val w = max(1, (image.width * f).roundToInt())
        val h = max(1, (image.height * f).roundToInt())
        val out = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
        val g = out.createGraphics()
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
        g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY)
        g.color = java.awt.Color.WHITE // transparent PNG areas
        g.fillRect(0, 0, w, h)
        g.drawImage(image, 0, 0, w, h, null)
        g.dispose()
        return out
    }

    /** Turned by 90° clockwise: the image's left edge becomes its top. */
    private fun rotate90(image: BufferedImage): BufferedImage {
        val out = BufferedImage(image.height, image.width, BufferedImage.TYPE_INT_RGB)
        for (y in 0 until image.height) for (x in 0 until image.width) out.setRGB(image.height - 1 - y, x, image.getRGB(x, y))
        return out
    }
}
