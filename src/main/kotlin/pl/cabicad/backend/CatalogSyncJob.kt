package pl.cabicad.backend

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import jakarta.annotation.PreDestroy
import org.slf4j.LoggerFactory
import org.springframework.context.annotation.Configuration
import org.springframework.http.HttpStatus
import org.springframework.scheduling.annotation.EnableScheduling
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.server.ResponseStatusException
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max
import kotlin.math.min

// ---- HTTP ---------------------------------------------------------------------------------------------------------

/** One GET of the catalog sync: the body, or null when the page is not there (404 / 410). Other failures throw. */
fun interface CatalogHttp {
    fun get(url: String): ByteArray?
}

class CatalogHttpException(message: String) : RuntimeException(message)

/** [CatalogHttp] using the JDK client: redirects, timeouts, one more try after 5 s when the server is busy / down. */
@org.springframework.stereotype.Component
class JdkCatalogHttp : CatalogHttp {
    private val client = HttpClient.newBuilder()
        .followRedirects(HttpClient.Redirect.NORMAL)
        .connectTimeout(Duration.ofSeconds(15))
        .build()

    override fun get(url: String): ByteArray? {
        val request = HttpRequest.newBuilder(URI.create(url))
            .timeout(Duration.ofSeconds(60))
            .header("User-Agent", USER_AGENT)
            .header("Accept-Language", "pl")
            .GET()
            .build()
        var problem = "?"
        repeat(2) { attempt ->
            if (attempt > 0) Thread.sleep(5_000)
            try {
                val response = client.send(request, HttpResponse.BodyHandlers.ofByteArray())
                when (val code = response.statusCode()) {
                    200 -> return response.body()
                    404, 410 -> return null
                    429, in 500..599 -> problem = "HTTP $code"
                    else -> throw CatalogHttpException("HTTP $code")
                }
            } catch (e: IOException) {
                problem = e.message ?: e.javaClass.simpleName
            }
        }
        throw CatalogHttpException(problem)
    }

    companion object {
        const val USER_AGENT = "CabiCAD catalog sync (own use)"
    }
}

// ---- robots.txt ---------------------------------------------------------------------------------------------------

/** The rules of a site's robots.txt for our crawler (the group of "cabicad", else of "*"); no file – everything allowed. */
class RobotsRules(private val allow: List<String>, private val disallow: List<String>, val crawlDelayMs: Long) {
    /** Allowed when no Disallow matches, or the longest matching rule is an Allow. */
    fun allowed(path: String): Boolean {
        val deny = disallow.filter { matches(it, path) }.maxOfOrNull { it.length } ?: return true
        val permit = allow.filter { matches(it, path) }.maxOfOrNull { it.length } ?: return false
        return permit >= deny
    }

    private fun matches(rule: String, path: String): Boolean {
        val anchored = rule.endsWith("$")
        val body = rule.removeSuffix("$")
        val regex = body.split('*').joinToString(".*") { Regex.escape(it) } + if (anchored) "$" else ""
        return Regex("^$regex").containsMatchIn(path)
    }

    companion object {
        fun parse(text: String?, agent: String = "cabicad"): RobotsRules {
            if (text == null) return RobotsRules(emptyList(), emptyList(), 0)
            val groups = mutableListOf<Pair<MutableList<String>, MutableList<Pair<String, String>>>>()
            var agentLine = false
            for (raw in text.lines()) {
                val line = raw.substringBefore('#').trim()
                if (line.isEmpty() || ':' !in line) continue
                val field = line.substringBefore(':').trim().lowercase()
                val value = line.substringAfter(':').trim()
                if (field == "user-agent") {
                    if (!agentLine) groups += mutableListOf<String>() to mutableListOf()
                    groups.last().first += value.lowercase()
                    agentLine = true
                } else {
                    agentLine = false
                    groups.lastOrNull()?.second?.add(field to value)
                }
            }
            // all the groups of our agent, else of "*" (one site may list "*" twice – ostermann.eu: Allow, then Disallows)
            val chosen = groups.filter { agent in it.first }.ifEmpty { groups.filter { "*" in it.first } }
            if (chosen.isEmpty()) return RobotsRules(emptyList(), emptyList(), 0)
            val rules = chosen.flatMap { it.second }
            val delay = rules.firstOrNull { it.first == "crawl-delay" }?.second?.toDoubleOrNull() ?: 0.0
            return RobotsRules(
                allow = rules.filter { it.first == "allow" && it.second.isNotEmpty() }.map { it.second },
                disallow = rules.filter { it.first == "disallow" && it.second.isNotEmpty() }.map { it.second },
                crawlDelayMs = (min(delay, 60.0) * 1000).toLong(),
            )
        }
    }
}

// ---- the state of a sync ------------------------------------------------------------------------------------------

data class CatalogSyncSettings(
    /** Automatic syncs (every [intervalDays]); a sync started by hand works always. */
    val enabled: Boolean = true,
    val intervalDays: Int = 7,
)

data class CatalogSyncRun(
    /** "manual" | "schedule" */
    val trigger: String,
    val startedAt: Instant,
    val finishedAt: Instant? = null,
    val ok: Boolean = false,
    /** Why it failed (null – ok). */
    val message: String? = null,
    /** Decors on the site. */
    val found: Int = 0,
    /** The boards (a decor of Kronospan may give several: chipboard, MDF, HDF, each texture; Swiss Krono – each structure). */
    val added: Int = 0,
    val updated: Int = 0,
    val unchanged: Int = 0,
    val discontinued: Int = 0,
    /** Neither boards nor edge bands CabiCAD takes (only laminates…). */
    val skipped: Int = 0,
    /** The edge bands. */
    val bandsAdded: Int = 0,
    val bandsUpdated: Int = 0,
    val bandsUnchanged: Int = 0,
    val bandsDiscontinued: Int = 0,
    val failed: Int = 0,
    /** Textures downloaded. */
    val images: Int = 0,
    val errors: List<String> = emptyList(),
)

data class CatalogSyncState(
    val settings: CatalogSyncSettings = CatalogSyncSettings(),
    val lastRun: CatalogSyncRun? = null,
    val lastSuccessAt: Instant? = null,
)

data class CatalogSyncProgress(
    /** "robots" | "sitemap" (Egger) | "products" (Kronospan, Swiss Krono – the lists of decors, the model's page) | "decors" */
    val phase: String,
    val done: Int,
    val total: Int,
)

data class CatalogSyncStatus(
    /** "egger" | "kronospan" | "swisskrono" */
    val source: String,
    /** "Egger" */
    val name: String,
    val sourceUrl: String,
    /** Automatic syncs allowed by the server ([schedulerEnv], e.g. CABICAD_EGGER_SYNC). */
    val schedulerEnabled: Boolean,
    /** The environment variable that turns the automatic syncs of this source off. */
    val schedulerEnv: String,
    val settings: CatalogSyncSettings,
    val running: Boolean,
    val progress: CatalogSyncProgress?,
    val lastRun: CatalogSyncRun?,
    val lastSuccessAt: Instant?,
    /** When the next automatic sync is due (null – automatic syncs off); in the past – at the next check (≤ 1 h). */
    val nextRunAt: Instant?,
)

/** Stops a sync with the reason shown to the user (robots.txt, the site's structure…). */
class SyncAbort(message: String) : RuntimeException(message)

/** The counts of one sync run, filled by the source ([CatalogSyncJob.syncSite]). */
class SyncCounts(private val log: (String) -> Unit) {
    var found = 0
    var added = 0
    var updated = 0
    var unchanged = 0
    var discontinued = 0
    var skipped = 0
    var bandsAdded = 0
    var bandsUpdated = 0
    var bandsUnchanged = 0
    var bandsDiscontinued = 0
    var failed = 0
    var images = 0
    var ok = false
    var message: String? = null
    val errors = mutableListOf<String>()

    fun error(text: String) {
        log(text)
        if (errors.size < MAX_ERRORS) errors += text.take(300)
    }

    /** Counts what [StoredBoardCatalogRepository.applySynced] did. */
    fun count(changes: List<SyncChanges>) = changes.forEach {
        when (it.board) {
            SyncChange.ADDED -> added++
            SyncChange.UPDATED -> updated++
            SyncChange.UNCHANGED -> unchanged++
            null -> {}
        }
        when (it.band) {
            SyncChange.ADDED -> bandsAdded++
            SyncChange.UPDATED -> bandsUpdated++
            SyncChange.UNCHANGED -> bandsUnchanged++
            null -> {}
        }
    }

    companion object {
        private const val MAX_ERRORS = 20
    }
}

/**
 * A background sync of the board catalog with a manufacturer's public site (one per source: [EggerCatalogSync],
 * [KronospanCatalogSync], [SwissKronoCatalogSync]): automatic syncs every [CatalogSyncSettings.intervalDays] days
 * (checked every hour by the source's own `@Scheduled` method calling [runIfDue]; after a failed one – again after
 * 6 h), a sync started by hand,
 * the status with the progress, the settings. One sync at a time per source, in its own thread; the state is kept in
 * `<data-dir>/<stateFile>`. What a sync reads from the site is the source's [syncSite].
 */
abstract class CatalogSyncJob(
    protected val store: StoredBoardCatalogRepository,
    protected val http: CatalogHttp,
    private val mapper: ObjectMapper,
    dataDir: String,
    stateFile: String,
    private val schedulerEnabled: Boolean,
    baseUrl: String,
) {
    /** "egger" – the API's path, the prefix of the sync keys ("egger:…"). */
    abstract val sourceId: String
    /** "Egger" – the brand of the boards. */
    abstract val sourceName: String
    /** The environment variable that turns the automatic syncs off. */
    abstract val schedulerEnv: String

    protected val log = LoggerFactory.getLogger(javaClass)
    protected val base = baseUrl.trimEnd('/')
    protected val baseHost: String? = runCatching { URI.create(base).host }.getOrNull()
    private val file: Path = Path.of(dataDir).toAbsolutePath().normalize().resolve(stateFile)
    private val lock = Any()
    private val running = AtomicBoolean(false)
    @Volatile protected var progress: CatalogSyncProgress? = null
    @Volatile private var cached: CatalogSyncState? = null
    private val executor: ExecutorService by lazy {
        Executors.newSingleThreadExecutor { Thread(it, "catalog-sync-$sourceId").apply { isDaemon = true } }
    }

    fun status(): CatalogSyncStatus {
        val state = state()
        return CatalogSyncStatus(
            source = sourceId,
            name = sourceName,
            sourceUrl = base,
            schedulerEnabled = schedulerEnabled,
            schedulerEnv = schedulerEnv,
            settings = state.settings,
            running = running.get(),
            progress = progress,
            lastRun = state.lastRun,
            lastSuccessAt = state.lastSuccessAt,
            nextRunAt = if (schedulerEnabled && state.settings.enabled) dueAt(state) else null,
        )
    }

    fun updateSettings(settings: CatalogSyncSettings): CatalogSyncStatus {
        if (settings.intervalDays !in 1..90) throw CatalogRequestException("Synchronizacja co 1 do 90 dni.")
        synchronized(lock) { save(state().copy(settings = settings)) }
        return status()
    }

    /** Starts a sync in the background (false – one is running already). */
    fun start(trigger: String): Boolean {
        if (!running.compareAndSet(false, true)) return false
        progress = CatalogSyncProgress("robots", 0, 0)
        executor.execute {
            try {
                sync(trigger)
            } finally {
                progress = null
                running.set(false)
            }
        }
        return true
    }

    /** The hourly check: a sync when one is due (and automatic syncs are on). */
    fun runIfDue() {
        if (!schedulerEnabled) return
        val state = state()
        if (!state.settings.enabled || running.get()) return
        if (!Instant.now().isBefore(dueAt(state))) start("schedule")
    }

    @PreDestroy
    fun stop() {
        executor.shutdownNow()
    }

    /** Reads the site and puts what it found in the catalog; a fatal problem – [SyncAbort] with the reason. */
    protected abstract fun syncSite(run: SyncCounts)

    /** A whole sync in the calling thread (the background job; tests). */
    internal fun sync(trigger: String) {
        val startedAt = Instant.now()
        val run = SyncCounts { log.warn("{} catalog sync: {}", sourceName, it) }
        try {
            syncSite(run)
        } catch (e: SyncAbort) {
            run.ok = false
            run.message = e.message
        } catch (e: InterruptedException) {
            run.ok = false
            run.message = "Przerwana (zamknięcie serwera)."
            Thread.currentThread().interrupt()
        } catch (e: Exception) {
            log.warn("{} catalog sync failed", sourceName, e)
            run.ok = false
            run.message = "Błąd: ${e.message ?: e.javaClass.simpleName}"
        }
        val result = CatalogSyncRun(
            trigger = trigger,
            startedAt = startedAt,
            finishedAt = Instant.now(),
            ok = run.ok,
            message = run.message,
            found = run.found,
            added = run.added,
            updated = run.updated,
            unchanged = run.unchanged,
            discontinued = run.discontinued,
            skipped = run.skipped,
            bandsAdded = run.bandsAdded,
            bandsUpdated = run.bandsUpdated,
            bandsUnchanged = run.bandsUnchanged,
            bandsDiscontinued = run.bandsDiscontinued,
            failed = run.failed,
            images = run.images,
            errors = run.errors.toList(),
        )
        log.info(
            "{} catalog sync ({}): ok={} found={} boards +{} ~{} ={} -{} bands +{} ~{} ={} -{} skipped={} failed={} images={}",
            sourceName, trigger, run.ok, run.found, run.added, run.updated, run.unchanged, run.discontinued,
            run.bandsAdded, run.bandsUpdated, run.bandsUnchanged, run.bandsDiscontinued, run.skipped, run.failed, run.images,
        )
        synchronized(lock) {
            val state = state()
            save(state.copy(lastRun = result, lastSuccessAt = if (run.ok) result.finishedAt else state.lastSuccessAt))
        }
    }

    /** A sync is good enough to mark what it did not find as withdrawn when at most max(5, 10 %) pages failed. */
    protected fun goodEnough(failed: Int, total: Int) = failed <= max(5, total / 10)

    protected fun text(url: String): String? = http.get(url)?.toString(Charsets.UTF_8)

    protected fun pause(ms: Long) {
        if (ms > 0) Thread.sleep(ms)
    }

    protected fun checkInterrupted() {
        if (Thread.currentThread().isInterrupted) throw InterruptedException()
    }

    /** Path + query of a link, when it is on our site (relative, or absolute to [baseHost]); else null. */
    protected fun sitePath(url: String): String? {
        val uri = runCatching { URI.create(url.trim()) }.getOrNull() ?: return null
        if (uri.host != null && uri.host != baseHost) return null
        val path = uri.rawPath?.takeIf { it.startsWith("/") } ?: return null
        return path + (uri.rawQuery?.let { "?$it" } ?: "")
    }

    private fun dueAt(state: CatalogSyncState): Instant {
        val byInterval = state.lastSuccessAt?.plus(Duration.ofDays(state.settings.intervalDays.toLong())) ?: Instant.EPOCH
        val last = state.lastRun
        val retry = if (last != null && !last.ok && last.finishedAt != null) last.finishedAt.plus(RETRY_AFTER) else Instant.EPOCH
        return maxOf(byInterval, retry)
    }

    private fun state(): CatalogSyncState = cached ?: synchronized(lock) {
        cached ?: load().also { cached = it }
    }

    private fun load(): CatalogSyncState {
        if (!Files.isRegularFile(file)) return CatalogSyncState()
        return try {
            mapper.readValue<CatalogSyncState>(file.toFile())
        } catch (e: Exception) {
            log.warn("Unreadable {} – starting over", file, e)
            CatalogSyncState()
        }
    }

    private fun save(state: CatalogSyncState) {
        Files.createDirectories(file.parent)
        val tmp = file.resolveSibling("${file.fileName}.tmp")
        mapper.writerWithDefaultPrettyPrinter().writeValue(tmp.toFile(), state)
        Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        cached = state
    }

    companion object {
        private val RETRY_AFTER: Duration = Duration.ofHours(6)
    }
}

@Configuration
@EnableScheduling
class SchedulingConfig

/**
 * The syncs of the catalog with the manufacturers' sites (Administrator → Synchronizacja płyt):
 * `GET /api/boards/catalog/sync` – the status of every source, `GET /{source}` – one ("egger", "kronospan", "swisskrono"),
 * `POST /{source}` – a sync now, `PUT /{source}/settings` – automatic syncs on / off and how often. Changes only from
 * this computer ([CatalogConfig]).
 */
@RestController
@RequestMapping("/api/boards/catalog/sync")
class CatalogSyncController(private val jobs: List<CatalogSyncJob>) {
    @GetMapping
    fun all(): List<CatalogSyncStatus> = jobs.sortedBy { it.sourceName }.map { it.status() }

    @GetMapping("/{source}")
    fun status(@PathVariable source: String): CatalogSyncStatus = job(source).status()

    @PostMapping("/{source}")
    fun start(@PathVariable source: String): CatalogSyncStatus {
        val job = job(source)
        job.start("manual")
        return job.status()
    }

    @PutMapping("/{source}/settings")
    fun settings(@PathVariable source: String, @RequestBody settings: CatalogSyncSettings): CatalogSyncStatus = job(source).updateSettings(settings)

    private fun job(source: String) = jobs.firstOrNull { it.sourceId == source }
        ?: throw ResponseStatusException(HttpStatus.NOT_FOUND, "Nie ma takiego źródła synchronizacji: $source")
}
