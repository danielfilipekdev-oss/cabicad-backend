package pl.cabicad.backend.models

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Service
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.time.Instant
import java.util.UUID

/**
 * The shared library of 3D models (biblioteka modeli – wspólna dla projektów): curated in the Administrator only. An
 * entry describes a model (name, description, category, tags, the real size, which way its front looks…) and refers
 * to its file in the store (`ModelAssetStore`) by hash. Kept in `<data-dir>/models/library.json`. A project that took a
 * model from the library has its own copy of the entry in its pool – removing it here takes nothing away from it.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
data class ModelSize(val width: Double = 600.0, val height: Double = 600.0, val depth: Double = 600.0)

@JsonIgnoreProperties(ignoreUnknown = true)
data class LibraryModel(
    val id: String = "",
    val asset: String = "",
    val original: String? = null,
    val name: String = "",
    val description: String = "",
    val category: String = "inne",
    val tags: List<String> = emptyList(),
    val size: ModelSize = ModelSize(),
    val bounds: List<Double> = listOf(1.0, 1.0, 1.0),
    val front: Int = 0,
    val triangles: Long = 0,
    val bytes: Long = 0,
    val source: Map<String, Any?> = emptyMap(),
    val createdAt: Long = 0,
    val updatedAt: Long = 0,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class LibraryFile(val format: Int = 1, val models: List<LibraryModel> = emptyList())

@Service
class ModelLibraryStore(
    private val mapper: ObjectMapper,
    private val assets: ModelAssetStore,
    @Value("\${cabicad.data-dir:./data}") dataDir: String,
) {
    private val file: Path = Path.of(dataDir).toAbsolutePath().normalize().resolve("models").resolve("library.json")

    companion object {
        val CATEGORIES = setOf("agd-duze", "agd-male", "rosliny", "oswietlenie", "dekoracje", "lazienka", "elektronika", "meble", "inne")
    }

    @Synchronized
    fun all(): List<LibraryModel> =
        if (!Files.exists(file)) emptyList()
        else runCatching { mapper.readValue<LibraryFile>(file.toFile()).models }.getOrDefault(emptyList())

    private fun save(list: List<LibraryModel>) {
        Files.createDirectories(file.parent)
        val tmp = Files.createTempFile(file.parent, "library", ".tmp")
        mapper.writerWithDefaultPrettyPrinter().writeValue(tmp.toFile(), LibraryFile(1, list))
        Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    }

    private fun clean(m: LibraryModel, id: String, created: Long): LibraryModel {
        val asset = assets.find(m.asset) ?: throw ModelRequestException("Nie ma pliku modelu ${m.asset} – najpierw dodaj plik.")
        if (m.original != null && assets.find(m.original) == null) throw ModelRequestException("Nie ma oryginalnego pliku modelu ${m.original}.")
        val name = m.name.trim().take(120).ifEmpty { throw ModelRequestException("Model musi mieć nazwę.") }
        fun dim(v: Double) = if (v.isFinite() && v > 0) v.coerceIn(5.0, 10000.0) else throw ModelRequestException("Wymiary modelu muszą być dodatnie.")
        if (m.bounds.size != 3 || m.bounds.any { !it.isFinite() || it <= 0 }) throw ModelRequestException("Zły rozmiar własny modelu (bounds).")
        val now = Instant.now().toEpochMilli()
        return m.copy(
            id = id,
            name = name,
            description = m.description.trim().take(2000),
            category = m.category.takeIf { it in CATEGORIES } ?: "inne",
            tags = m.tags.map { it.trim().take(40) }.filter { it.isNotEmpty() }.distinct().take(30),
            size = ModelSize(dim(m.size.width), dim(m.size.height), dim(m.size.depth)),
            front = ((m.front % 4) + 4) % 4,
            triangles = asset.triangles,
            bytes = asset.bytes,
            createdAt = created,
            updatedAt = now,
        )
    }

    @Synchronized
    fun add(m: LibraryModel): LibraryModel {
        val list = all()
        list.firstOrNull { it.asset == m.asset }?.let { throw ModelRequestException("Ten model jest już w bibliotece jako „${it.name}”.") }
        val entry = clean(m, "lib-" + UUID.randomUUID().toString().take(12), Instant.now().toEpochMilli())
        save(list + entry)
        return entry
    }

    @Synchronized
    fun update(id: String, m: LibraryModel): LibraryModel {
        val list = all()
        val old = list.firstOrNull { it.id == id } ?: throw ModelNotFoundException("Nie ma modelu $id w bibliotece.")
        val entry = clean(m.copy(asset = old.asset, original = old.original, source = old.source), id, old.createdAt)
        save(list.map { if (it.id == id) entry else it })
        return entry
    }

    @Synchronized
    fun remove(id: String) {
        val list = all()
        if (list.none { it.id == id }) throw ModelNotFoundException("Nie ma modelu $id w bibliotece.")
        save(list.filterNot { it.id == id })
    }
}

@RestController
@RequestMapping("/api/models/library")
class ModelLibraryController(private val library: ModelLibraryStore) {
    @GetMapping
    fun list(): List<LibraryModel> = library.all()

    @PostMapping
    fun add(@RequestBody body: LibraryModel): LibraryModel = library.add(body)

    @PutMapping("/{id}")
    fun update(@PathVariable id: String, @RequestBody body: LibraryModel): LibraryModel = library.update(id, body)

    @DeleteMapping("/{id}")
    fun remove(@PathVariable id: String): Map<String, Boolean> {
        library.remove(id)
        return mapOf("removed" to true)
    }
}
