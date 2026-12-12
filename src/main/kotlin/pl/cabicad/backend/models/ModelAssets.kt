package pl.cabicad.backend.models

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.annotation.Configuration
import org.springframework.http.CacheControl
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.stereotype.Service
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.bind.annotation.RestControllerAdvice
import org.springframework.web.servlet.HandlerInterceptor
import org.springframework.web.servlet.config.annotation.InterceptorRegistry
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer
import java.net.InetAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.time.Duration
import java.time.Instant
import java.util.concurrent.TimeUnit

/**
 * 3D models of the rooms (modele 3D – lodówka, pralka, kwiatek…): the files. Every GLB is kept once, under the SHA-256
 * of its bytes (`<data-dir>/models/assets/<hash>.glb`) – the projects' pools, the shared library and the things in the
 * rooms only refer to it, so a model used in many rooms / projects is one file. A file is checked before it is kept
 * (`GlbCheck`): a single binary glTF 2.0 with everything inside (a glTF pointing to other files would make the browser
 * fetch them), known extensions only. Next to it its pictures (`<hash>-front.webp`, `<hash>-34.webp`) made by the
 * browser when it took the model in.
 */

/** A file / request the store does not take – 400 with the reason (Polish, for the user). */
class ModelRequestException(message: String) : RuntimeException(message)

/** A change of the models from another computer while `cabicad.models.allow-remote` is off – 403. */
class ModelForbiddenException(message: String) : RuntimeException(message)

class ModelNotFoundException(message: String) : RuntimeException(message)

data class ModelError(val message: String, val code: String)

/** What the check found out about a GLB. */
data class GlbInfo(val bytes: Int, val meshes: Int, val triangles: Long, val extensions: List<String>)

object GlbCheck {
    const val MAX_BYTES = 60 * 1024 * 1024
    private const val MAGIC = 0x46546C67 // "glTF"
    private const val JSON_CHUNK = 0x4E4F534A
    private const val BIN_CHUNK = 0x004E4942

    /** Extensions a model may need: three.js reads them without anything fetched from elsewhere. */
    private val ALLOWED = setOf(
        "KHR_mesh_quantization", "EXT_meshopt_compression", "KHR_texture_transform", "EXT_texture_webp",
        "KHR_texture_basisu", "KHR_lights_punctual", "KHR_animation_pointer", "EXT_mesh_gpu_instancing",
    )

    private fun allowed(ext: String) = ext in ALLOWED || ext.startsWith("KHR_materials_")

    fun check(bytes: ByteArray, mapper: ObjectMapper): GlbInfo {
        if (bytes.size < 20) throw ModelRequestException("To nie jest plik GLB (za krótki).")
        if (bytes.size > MAX_BYTES) throw ModelRequestException("Plik modelu jest za duży (${bytes.size / (1024 * 1024)} MB, najwyżej ${MAX_BYTES / (1024 * 1024)} MB).")
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        if (buf.getInt(0) != MAGIC) throw ModelRequestException("To nie jest plik GLB (binarny glTF). Zapisz model jako .glb – jeden plik z teksturami w środku.")
        val version = buf.getInt(4)
        if (version != 2) throw ModelRequestException("Obsługiwany jest tylko glTF 2.0 (plik ma wersję $version).")
        if (buf.getInt(8).toLong() != bytes.size.toLong()) throw ModelRequestException("Plik GLB jest uszkodzony (długość się nie zgadza).")
        val jsonLength = buf.getInt(12)
        if (buf.getInt(16) != JSON_CHUNK || jsonLength <= 0 || 20L + jsonLength > bytes.size) throw ModelRequestException("Plik GLB jest uszkodzony (brak opisu JSON).")
        val json = runCatching { mapper.readTree(bytes.copyOfRange(20, 20 + jsonLength)) }.getOrNull()
            ?: throw ModelRequestException("Plik GLB jest uszkodzony (nieczytelny opis JSON).")
        var offset = 20 + jsonLength
        var bin = 0
        while (offset + 8 <= bytes.size) {
            val length = buf.getInt(offset)
            val type = buf.getInt(offset + 4)
            if (length < 0 || offset + 8L + length > bytes.size) throw ModelRequestException("Plik GLB jest uszkodzony (urwany fragment danych).")
            if (type == BIN_CHUNK) bin = length
            offset += 8 + length
        }
        if (json.path("asset").path("version").asText() != "2.0") throw ModelRequestException("Obsługiwany jest tylko glTF 2.0.")
        // everything inside: buffers / images pointing to other files are refused (the loader would fetch them)
        val external = (json.path("buffers").toList() + json.path("images").toList())
            .mapNotNull { it.path("uri").takeIf { u -> u.isTextual }?.asText() }
            .filterNot { it.startsWith("data:") }
        if (external.isNotEmpty()) throw ModelRequestException("Model odwołuje się do zewnętrznych plików (${external.take(3).joinToString()}). Potrzebny jeden plik GLB z danymi i teksturami w środku.")
        if (json.path("buffers").any { !it.has("uri") } && bin == 0) throw ModelRequestException("Plik GLB jest uszkodzony (brak danych binarnych).")
        val required = json.path("extensionsRequired").map { it.asText() }
        if ("KHR_draco_mesh_compression" in required) throw ModelRequestException("Model jest skompresowany metodą Draco – nieobsługiwana. Zapisz go bez kompresji Draco (np. z kompresją meshopt albo bez kompresji).")
        val unknown = required.filterNot(::allowed)
        if (unknown.isNotEmpty()) throw ModelRequestException("Model wymaga nieobsługiwanych rozszerzeń: ${unknown.joinToString()}.")
        val meshes = json.path("meshes").size()
        if (meshes == 0) throw ModelRequestException("W pliku nie ma żadnej siatki (geometrii).")
        return GlbInfo(bytes.size, meshes, triangles(json), json.path("extensionsUsed").map { it.asText() })
    }

    /** Triangles drawn: every node with a mesh counts its primitives (indices / positions ÷ 3, triangle modes). */
    private fun triangles(json: JsonNode): Long {
        val accessors = json.path("accessors")
        val meshes = json.path("meshes")
        fun meshTriangles(m: JsonNode): Long = m.path("primitives").sumOf { p ->
            val mode = p.path("mode").asInt(4)
            val count = if (p.has("indices")) accessors.path(p.path("indices").asInt()).path("count").asLong()
            else accessors.path(p.path("attributes").path("POSITION").asInt(-1)).path("count").asLong()
            when (mode) {
                4 -> count / 3
                5, 6 -> maxOf(0, count - 2)
                else -> 0L
            }
        }
        val used = json.path("nodes").mapNotNull { n -> n.path("mesh").takeIf { it.isInt }?.asInt() }
        val ids = used.ifEmpty { (0 until meshes.size()).toList() }
        return ids.sumOf { meshTriangles(meshes.path(it)) }
    }
}

/** A kept file. */
data class ModelAsset(val hash: String, val bytes: Long, val triangles: Long, val createdAt: Long, val views: List<String>)

@Service
class ModelAssetStore(
    private val mapper: ObjectMapper,
    @Value("\${cabicad.data-dir:./data}") dataDir: String,
) {
    val dir: Path = Path.of(dataDir).toAbsolutePath().normalize().resolve("models").resolve("assets")

    companion object {
        val HASH = Regex("^[0-9a-f]{64}$")
        val VIEWS = setOf("front", "34")
        const val MAX_PICTURE = 2 * 1024 * 1024
    }

    private fun glb(hash: String) = dir.resolve("$hash.glb")
    private fun meta(hash: String) = dir.resolve("$hash.json")
    private fun picturePath(hash: String, view: String) = dir.resolve("$hash-$view.webp")

    private fun checkHash(hash: String) {
        if (!HASH.matches(hash)) throw ModelRequestException("Zły identyfikator pliku modelu.")
    }

    /** Checks and keeps a GLB (once – the same bytes give the same hash). */
    @Synchronized
    fun put(bytes: ByteArray): ModelAsset {
        val info = GlbCheck.check(bytes, mapper)
        val hash = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        Files.createDirectories(dir)
        if (!Files.exists(glb(hash))) {
            val tmp = Files.createTempFile(dir, hash, ".tmp")
            Files.write(tmp, bytes)
            Files.move(tmp, glb(hash), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            mapper.writeValue(meta(hash).toFile(), mapOf("bytes" to info.bytes, "triangles" to info.triangles, "createdAt" to Instant.now().toEpochMilli()))
        }
        return find(hash)!!
    }

    fun find(hash: String): ModelAsset? {
        if (!HASH.matches(hash) || !Files.exists(glb(hash))) return null
        val m = runCatching { mapper.readTree(meta(hash).toFile()) }.getOrNull()
        return ModelAsset(
            hash,
            Files.size(glb(hash)),
            m?.path("triangles")?.asLong() ?: 0,
            m?.path("createdAt")?.asLong() ?: Files.getLastModifiedTime(glb(hash)).toMillis(),
            VIEWS.filter { Files.exists(picturePath(hash, it)) },
        )
    }

    fun bytes(hash: String): ByteArray {
        checkHash(hash)
        if (!Files.exists(glb(hash))) throw ModelNotFoundException("Nie ma pliku modelu $hash.")
        return Files.readAllBytes(glb(hash))
    }

    /** A picture of the model (WebP or PNG, ≤ 2 MB) – kept as made by the browser. */
    fun putPicture(hash: String, view: String, bytes: ByteArray) {
        checkHash(hash)
        if (view !in VIEWS) throw ModelRequestException("Nieznany widok miniatury: $view.")
        if (!Files.exists(glb(hash))) throw ModelNotFoundException("Nie ma pliku modelu $hash.")
        if (bytes.size > MAX_PICTURE) throw ModelRequestException("Miniatura jest za duża.")
        val webp = bytes.size > 12 && String(bytes, 0, 4, Charsets.US_ASCII) == "RIFF" && String(bytes, 8, 4, Charsets.US_ASCII) == "WEBP"
        val png = bytes.size > 8 && bytes[0] == 0x89.toByte() && String(bytes, 1, 3, Charsets.US_ASCII) == "PNG"
        if (!webp && !png) throw ModelRequestException("Miniatura musi być obrazem WebP albo PNG.")
        Files.write(picturePath(hash, view), bytes)
    }

    fun picture(hash: String, view: String): Pair<ByteArray, MediaType> {
        checkHash(hash)
        val p = picturePath(hash, view)
        if (view !in VIEWS || !Files.exists(p)) throw ModelNotFoundException("Nie ma miniatury.")
        val bytes = Files.readAllBytes(p)
        val type = if (bytes.size > 4 && String(bytes, 0, 4, Charsets.US_ASCII) == "RIFF") MediaType.parseMediaType("image/webp") else MediaType.IMAGE_PNG
        return bytes to type
    }

    fun all(): List<ModelAsset> {
        if (!Files.isDirectory(dir)) return emptyList()
        return Files.list(dir).use { s -> s.toList() }
            .mapNotNull { p -> p.fileName.toString().removeSuffix(".glb").takeIf { p.toString().endsWith(".glb") && HASH.matches(it) } }
            .mapNotNull(::find)
    }

    /** Files nothing refers to any more (not in `keep`, older than `olderThan`) – removed with their pictures. */
    @Synchronized
    fun cleanup(keep: Set<String>, olderThan: Duration): List<String> {
        val limit = Instant.now().minus(olderThan).toEpochMilli()
        val gone = all().filter { it.hash !in keep && it.createdAt < limit }.map { it.hash }
        for (h in gone) {
            Files.deleteIfExists(glb(h))
            Files.deleteIfExists(meta(h))
            VIEWS.forEach { Files.deleteIfExists(picturePath(h, it)) }
        }
        return gone
    }
}

data class CleanupRequest(val keep: List<String> = emptyList(), val olderThanDays: Int = 7)

@RestController
@RequestMapping("/api/models/assets")
class ModelAssetController(private val store: ModelAssetStore) {
    private val immutable = CacheControl.maxAge(365, TimeUnit.DAYS).cachePublic().immutable()

    @PostMapping(consumes = [MediaType.ALL_VALUE])
    fun upload(request: HttpServletRequest): ModelAsset {
        val bytes = request.inputStream.use { it.readNBytes(GlbCheck.MAX_BYTES + 1) }
        return store.put(bytes)
    }

    @GetMapping
    fun list(): List<ModelAsset> = store.all()

    @GetMapping("/{hash}.glb")
    fun glb(@PathVariable hash: String): ResponseEntity<ByteArray> =
        ResponseEntity.ok().cacheControl(immutable).contentType(MediaType.parseMediaType("model/gltf-binary")).body(store.bytes(hash))

    @GetMapping("/{hash}")
    fun info(@PathVariable hash: String): ModelAsset = store.find(hash) ?: throw ModelNotFoundException("Nie ma pliku modelu $hash.")

    @PutMapping("/{hash}/pictures/{view}", consumes = [MediaType.ALL_VALUE])
    fun putPicture(@PathVariable hash: String, @PathVariable view: String, request: HttpServletRequest): ModelAsset {
        store.putPicture(hash, view, request.inputStream.use { it.readNBytes(ModelAssetStore.MAX_PICTURE + 1) })
        return store.find(hash)!!
    }

    @GetMapping("/{hash}/pictures/{view}")
    fun picture(@PathVariable hash: String, @PathVariable view: String): ResponseEntity<ByteArray> {
        val (bytes, type) = store.picture(hash, view)
        return ResponseEntity.ok().cacheControl(CacheControl.maxAge(1, TimeUnit.HOURS)).contentType(type).body(bytes)
    }

    @PostMapping("/cleanup")
    fun cleanup(@RequestBody body: CleanupRequest): Map<String, Any> {
        val gone = store.cleanup(body.keep.toSet(), Duration.ofDays(body.olderThanDays.coerceIn(0, 3650).toLong()))
        return mapOf("removed" to gone.size, "hashes" to gone)
    }
}

@RestControllerAdvice(basePackages = ["pl.cabicad.backend.models"])
class ModelExceptionHandler {
    @ExceptionHandler(ModelRequestException::class)
    fun request(e: ModelRequestException) = ResponseEntity.badRequest().body(ModelError(e.message ?: "", "bad-request"))

    @ExceptionHandler(ModelForbiddenException::class)
    fun forbidden(e: ModelForbiddenException) = ResponseEntity.status(HttpStatus.FORBIDDEN).body(ModelError(e.message ?: "", "forbidden"))

    @ExceptionHandler(ModelNotFoundException::class)
    fun notFound(e: ModelNotFoundException) = ResponseEntity.status(HttpStatus.NOT_FOUND).body(ModelError(e.message ?: "", "not-found"))
}

/**
 * Reading the models (files, pictures, the library) is open to everyone (the frontend on another device of the network
 * still draws them); everything else under `/api/models/` – adding files, the library's changes, generating (it spends
 * the owner's credits) – only from the computer the backend runs on, unless `cabicad.models.allow-remote`.
 */
@Configuration
class ModelsConfig(@Value("\${cabicad.models.allow-remote:false}") private val allowRemote: Boolean) : WebMvcConfigurer {
    override fun addInterceptors(registry: InterceptorRegistry) {
        registry.addInterceptor(object : HandlerInterceptor {
            override fun preHandle(request: HttpServletRequest, response: HttpServletResponse, handler: Any): Boolean {
                if (request.method == "GET" || request.method == "HEAD" || request.method == "OPTIONS") return true
                if (allowRemote || isLoopback(request.remoteAddr)) return true
                throw ModelForbiddenException("Modele 3D można dodawać, zmieniać i generować tylko z komputera, na którym działa backend (cabicad.models.allow-remote).")
            }
        }).addPathPatterns("/api/models/**")
    }

    private fun isLoopback(address: String?): Boolean =
        address != null && address.all { it.isDigit() || it in "abcdefABCDEF.:%" } &&
            runCatching { InetAddress.getByName(address).isLoopbackAddress }.getOrDefault(false)
}
