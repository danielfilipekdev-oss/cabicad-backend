package pl.cabicad.backend

import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.annotation.Configuration
import org.springframework.http.CacheControl
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.stereotype.Component
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.bind.annotation.RestControllerAdvice
import org.springframework.web.servlet.HandlerInterceptor
import org.springframework.web.servlet.config.annotation.InterceptorRegistry
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer
import java.net.InetAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/** Image bytes + their media type. */
class TextureImage(val bytes: ByteArray, val contentType: String)

/** Downloads a texture image from the manufacturer's server (null = not available). */
fun interface TextureFetcher {
    fun fetch(url: String): TextureImage?
}

/** [TextureFetcher] using the JDK HTTP client (follows redirects, 20 s timeout). */
@Component
class HttpTextureFetcher : TextureFetcher {
    private val client = HttpClient.newBuilder()
        .followRedirects(HttpClient.Redirect.NORMAL)
        .connectTimeout(Duration.ofSeconds(10))
        .build()

    override fun fetch(url: String): TextureImage? {
        val request = HttpRequest.newBuilder(URI.create(url))
            .timeout(Duration.ofSeconds(20))
            .header("User-Agent", "Mozilla/5.0 (CabiCAD texture proxy)")
            .header("Accept", "image/*")
            .GET()
            .build()
        val response = client.send(request, HttpResponse.BodyHandlers.ofByteArray())
        val type = response.headers().firstValue("Content-Type").orElse("")
        if (response.statusCode() != 200 || !type.startsWith("image/")) return null
        return TextureImage(response.body(), type)
    }
}

/**
 * Proxy of the texture images: downloads an image of a catalog entry from the manufacturer once and
 * keeps it in memory (browsers need the images from our origin – WebGL textures require CORS, which the
 * manufacturers' servers do not always send). Used by the board and the edge band catalogs.
 */
@Component
class TextureProxy(private val fetcher: TextureFetcher) {
    private val cache = ConcurrentHashMap<String, TextureImage>()

    /** The image of the URL – from the memory, else downloaded (null – the download failed). */
    fun image(url: String): TextureImage? = cache[url] ?: runCatching { fetcher.fetch(url) }.getOrNull()?.also { cache[url] = it }

    /**
     * The texture of a catalog entry: `local:<file>` – made by the sync ([localBytes]; the frontend's URL carries the
     * file name, so 30 days in the cache), else the manufacturer's image through [serve].
     */
    fun serveTexture(url: String?, localBytes: () -> ByteArray?): ResponseEntity<ByteArray> {
        if (url == null || !url.startsWith(StoredBoardCatalogRepository.LOCAL_PREFIX)) return serve(url)
        val bytes = localBytes() ?: return ResponseEntity.notFound().build()
        return ResponseEntity.ok().contentType(MediaType.IMAGE_JPEG).cacheControl(CacheControl.maxAge(30, TimeUnit.DAYS)).body(bytes)
    }

    /** 404 when there is no URL (unknown entry / no image), 502 when the download fails. */
    fun serve(url: String?): ResponseEntity<ByteArray> {
        if (url == null) return ResponseEntity.notFound().build()
        val image = image(url) ?: return ResponseEntity.status(HttpStatus.BAD_GATEWAY).build()
        return ResponseEntity.ok()
            .contentType(MediaType.parseMediaType(image.contentType))
            .cacheControl(CacheControl.maxAge(1, TimeUnit.DAYS))
            .body(image.bytes)
    }
}

/**
 * Board catalog API:
 *  - `GET /api/boards/catalog` – types, brands and concrete boards for the board picker,
 *  - `GET /api/boards/{id}/texture` – the board's texture image: an uploaded / synced one from the disk, else proxied
 *    from the manufacturer ([TextureProxy]; only URLs of the catalog are fetched),
 *  - `GET /api/boards/{id}/thumbnail` – the same image scaled down ([Thumbnails]),
 * The catalog is not edited by hand – only the sync with the manufacturers changes it ([CatalogSyncController]).
 */
@RestController
@RequestMapping("/api/boards")
class BoardCatalogController(
    private val repository: StoredBoardCatalogRepository,
    private val textures: TextureProxy,
    private val thumbnails: Thumbnails,
) {
    @GetMapping("/catalog")
    fun catalog(): BoardCatalog = repository.catalog()

    @GetMapping("/{id}/texture")
    fun texture(@PathVariable id: String): ResponseEntity<ByteArray> =
        textures.serveTexture(repository.findBoard(id)?.textureUrl) { repository.textureBytes(id) }

    @GetMapping("/{id}/thumbnail")
    fun thumbnail(@PathVariable id: String): ResponseEntity<ByteArray> =
        thumbnails.serve(repository.findBoard(id)?.textureUrl) { repository.textureBytes(id) }
}

/**
 * Thumbnails of the catalog's textures ([THUMBNAIL] px, JPG) – the swatches of the lists: the synced catalog has
 * hundreds of decors, their full textures would be too much. Kept in memory by the texture URL (`local:<file>` changes
 * with the image).
 */
@Component
class Thumbnails(private val textures: TextureProxy) {
    private val cache = ConcurrentHashMap<String, ByteArray>()

    /** [url] – the entry's texture URL: `local:<file>` → [localBytes], else the manufacturer's (through [TextureProxy]). */
    fun serve(url: String?, localBytes: () -> ByteArray?): ResponseEntity<ByteArray> {
        url ?: return ResponseEntity.notFound().build()
        val local = url.startsWith(StoredBoardCatalogRepository.LOCAL_PREFIX)
        val bytes = cache[url] ?: run {
            val source = (if (local) localBytes() else textures.image(url)?.bytes)
                ?: return ResponseEntity.status(if (local) HttpStatus.NOT_FOUND else HttpStatus.BAD_GATEWAY).build()
            val image = runCatching { TextureImages.prepare(source, false, THUMBNAIL) }.getOrNull()
                ?: return ResponseEntity.status(HttpStatus.BAD_GATEWAY).build()
            TextureImages.jpeg(image, 0.85f).also { cache[url] = it }
        }
        return ResponseEntity.ok().contentType(MediaType.IMAGE_JPEG).cacheControl(CacheControl.maxAge(30, TimeUnit.DAYS)).body(bytes)
    }

    companion object {
        /** The longer side of a thumbnail [px]. */
        const val THUMBNAIL = 160
    }
}

data class CatalogError(val message: String, val code: String)

@RestControllerAdvice(assignableTypes = [BoardCatalogController::class, CatalogSyncController::class])
class CatalogExceptionHandler {
    @ExceptionHandler(CatalogRequestException::class)
    fun request(e: CatalogRequestException) = ResponseEntity.badRequest().body(CatalogError(e.message ?: "", "bad-request"))

    @ExceptionHandler(CatalogForbiddenException::class)
    fun forbidden(e: CatalogForbiddenException) = ResponseEntity.status(HttpStatus.FORBIDDEN).body(CatalogError(e.message ?: "", "forbidden"))
}

/**
 * The catalog's sync is started / set only from the computer the backend runs on (like the AI settings): reading the
 * catalog is open to everyone (the frontend on another device of the network still draws the boards), the other
 * methods under `/api/boards/catalog/` need loopback – unless `cabicad.catalog.allow-remote`.
 */
@Configuration
class CatalogConfig(@Value("\${cabicad.catalog.allow-remote:false}") private val allowRemote: Boolean) : WebMvcConfigurer {
    override fun addInterceptors(registry: InterceptorRegistry) {
        registry.addInterceptor(object : HandlerInterceptor {
            override fun preHandle(request: HttpServletRequest, response: HttpServletResponse, handler: Any): Boolean {
                if (request.method == "GET" || request.method == "HEAD" || request.method == "OPTIONS") return true
                if (allowRemote || isLoopback(request.remoteAddr)) return true
                throw CatalogForbiddenException("Synchronizację płyt można uruchamiać i ustawiać tylko z komputera, na którym działa backend (cabicad.catalog.allow-remote).")
            }
        }).addPathPatterns("/api/boards/catalog/**")
    }

    private fun isLoopback(address: String?): Boolean =
        address != null && address.all { it.isDigit() || it in "abcdefABCDEF.:%" } &&
            runCatching { InetAddress.getByName(address).isLoopbackAddress }.getOrDefault(false)
}
