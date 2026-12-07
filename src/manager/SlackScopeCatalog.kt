package com.fantamomo.slack.approver.manager

import com.fantamomo.slack.approver.data.SharedData
import com.fantamomo.slack.approver.db.InstallRequestScopeTable
import com.fantamomo.slack.approver.db.ScopeCatalogTable
import com.fantamomo.slack.approver.model.ScopeMatcher
import com.fantamomo.slack.approver.model.ScopeType
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.*
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.r2dbc.select
import org.jetbrains.exposed.v1.r2dbc.selectAll
import org.jetbrains.exposed.v1.r2dbc.upsert
import org.slf4j.LoggerFactory
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

// a scope Slack offers, tokenTypes are lowercase (bot, user, legacy bot, configuration, app-level)
data class KnownScope(
    val name: String,
    val tokenTypes: Set<String>,
    val description: String?,
) {
    // the token types an app can request this scope for in an installation (bot and/or user),
    // empty if we do not know it (then the scope is treated as both)
    val requestTokenTypes: List<String> = listOf("bot", "user").filter { it in tokenTypes }

    fun supports(type: ScopeType): Boolean = when (type) {
        ScopeType.BOTH -> true
        ScopeType.BOT -> requestTokenTypes.isEmpty() || "bot" in requestTokenTypes
        ScopeType.USER -> requestTokenTypes.isEmpty() || "user" in requestTokenTypes
    }
}

// Knows all OAuth scopes Slack offers.
//
// Slack has no Web API method that lists all scopes (apps.permissions.* and the admin API only know the scopes of a
// single app, workflow or request). The best source is the machine-readable scope list behind Slack's developer docs
// (https://docs.slack.dev/reference/scopes, the page loads it from SOURCE_URL), which is fetched on every startup.
// The last successfully fetched list is stored in the database (used when Slack's docs can not be reached), and a
// bundled list (resources/slack/scopes.json) is always merged in, so deprecated scopes which are no longer
// documented (e.g. workflow.steps:execute) and scopes we have seen in real requests are still known.
object SlackScopeCatalog {
    private val logger = LoggerFactory.getLogger(SlackScopeCatalog::class.java)

    const val SOURCE_URL = "https://docs.slack.dev/reference/scopes.json"

    private const val BUNDLED_RESOURCE = "slack/scopes.json"
    private const val DB_SOURCE = "slack_docs"

    // a fetched list with fewer scopes is most likely broken (the docs list has ~130 scopes)
    private const val MIN_EXPECTED_SCOPES = 50

    private val FETCH_TIMEOUT = 20.seconds

    enum class Source(val label: String) {
        BUNDLED("bundled list"),
        DATABASE("last fetched list (Slack docs could not be reached)"),
        SLACK_DOCS("Slack developer docs"),
    }

    private val bundled: List<KnownScope> by lazy {
        try {
            val text = SlackScopeCatalog::class.java.classLoader.getResourceAsStream(BUNDLED_RESOURCE)
                ?.use { it.readBytes().decodeToString() }
            if (text == null) {
                logger.error("The bundled scope list $BUNDLED_RESOURCE is missing")
                emptyList()
            } else parse(text)
        } catch (e: Exception) {
            logger.error("Could not read the bundled scope list", e)
            emptyList()
        }
    }

    @Volatile
    private var scopes: Map<String, KnownScope> = emptyMap()

    @Volatile
    var source: Source = Source.BUNDLED
        private set

    // when the used list was fetched (null for the bundled list)
    @Volatile
    var fetchedAt: Instant? = null
        private set

    // all known scopes, sorted by name (the bundled list until load() finished)
    fun all(): List<KnownScope> = current().values.sortedBy { it.name }

    fun find(name: String): KnownScope? = current()[name.trim().lowercase()]

    fun isKnown(name: String): Boolean = find(name) != null

    val size: Int get() = current().size

    private fun current(): Map<String, KnownScope> = scopes.ifEmpty { merge(bundled) }

    // the known scopes a pattern matches (and which can be requested with a token of the given type)
    fun matching(matcher: ScopeMatcher, type: ScopeType = ScopeType.BOTH): List<KnownScope> =
        all().filter { matcher.match(it.name) && it.supports(type) }

    fun matching(pattern: String, type: ScopeType = ScopeType.BOTH): List<KnownScope> =
        runCatching { ScopeMatcher.fromString(pattern) }.getOrNull()?.let { matching(it, type) } ?: emptyList()

    // a problem with a rule pattern. invalid: the pattern can not be used at all (otherwise it matches no known
    // scope, which may still be wanted, e.g. for a brand-new scope)
    data class PatternProblem(val message: String, val invalid: Boolean)

    // a problem with a rule pattern, or null if the pattern is fine. The bare * is always fine.
    fun validatePattern(pattern: String, type: ScopeType = ScopeType.BOTH): PatternProblem? {
        val trimmed = pattern.trim()
        if (trimmed.isEmpty()) return PatternProblem("The pattern must not be empty.", invalid = true)
        val matcher = try {
            ScopeMatcher.fromString(trimmed)
        } catch (e: Exception) {
            val reason = e.message?.lineSequence()?.firstOrNull()?.take(100) ?: "unknown error"
            return PatternProblem("This is not a valid regular expression: $reason", invalid = true)
        }
        if (matcher is ScopeMatcher.AllScopeMatcher) return null
        val byName = matching(matcher)
        if (byName.isEmpty()) {
            val hint = if (matcher is ScopeMatcher.DirectScopeMatcher) closest(trimmed)?.let { " Did you mean $it?" } ?: "" else ""
            return PatternProblem("\"$trimmed\" matches none of the $size known Slack scopes.$hint", invalid = false)
        }
        if (byName.none { it.supports(type) }) {
            val kind = if (type == ScopeType.BOT) "bot" else "user"
            return PatternProblem(
                "\"$trimmed\" only matches scopes that can not be requested as $kind scope " +
                        "(${byName.take(3).joinToString { it.name }}${if (byName.size > 3) ", ..." else ""}).",
                invalid = false
            )
        }
        return null
    }

    // the known scope with the smallest edit distance (for typos), if it is close enough
    private fun closest(name: String): String? {
        val lower = name.lowercase()
        return all()
            .map { it.name to editDistance(lower, it.name) }
            .filter { it.second <= maxOf(2, lower.length / 5) }
            .minByOrNull { it.second }
            ?.first
    }

    private fun editDistance(a: String, b: String): Int {
        var previous = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            val current = IntArray(b.length + 1)
            current[0] = i
            for (j in 1..b.length) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                current[j] = minOf(previous[j] + 1, current[j - 1] + 1, previous[j - 1] + cost)
            }
            previous = current
        }
        return previous[b.length]
    }

    // loads the list on startup: Slack's docs, otherwise the last fetched list from the database, otherwise only the
    // bundled list. The bundled list and the scopes of real requests are always added.
    suspend fun load() {
        var primary: List<KnownScope> = emptyList()
        var newSource = Source.BUNDLED
        var newFetchedAt: Instant? = null

        try {
            val (text, list) = fetch()
            primary = list
            newSource = Source.SLACK_DOCS
            newFetchedAt = Clock.System.now()
            try {
                store(text, newFetchedAt)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.warn("Could not store the fetched scope list", e)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.warn("Could not fetch the scope list from $SOURCE_URL: ${e.message}")
            try {
                val stored = loadStored()
                if (stored != null) {
                    primary = stored.first
                    newSource = Source.DATABASE
                    newFetchedAt = stored.second
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.warn("Could not load the stored scope list", e)
            }
        }

        val requested = try {
            requestedScopes()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.warn("Could not load the scopes of previous requests", e)
            emptyList()
        }

        val merged = merge(primary, bundled, requested)
        scopes = merged
        source = newSource
        fetchedAt = newFetchedAt

        logger.info(
            "Loaded ${merged.size} Slack scopes (${primary.size} from the ${newSource.label}, " +
                    "${bundled.size} bundled, ${requested.size} seen in requests)"
        )
    }

    // the first list wins, later lists only add scopes (and token types) the earlier ones do not know
    private fun merge(vararg lists: List<KnownScope>): Map<String, KnownScope> {
        val result = LinkedHashMap<String, KnownScope>()
        for (list in lists) {
            for (scope in list) {
                val key = scope.name.trim().lowercase()
                if (key.isEmpty()) continue
                val existing = result[key]
                result[key] = if (existing == null) {
                    scope.copy(name = key)
                } else {
                    existing.copy(
                        tokenTypes = existing.tokenTypes + scope.tokenTypes,
                        description = existing.description ?: scope.description
                    )
                }
            }
        }
        return result
    }

    private suspend fun fetch(): Pair<String, List<KnownScope>> = withTimeout(FETCH_TIMEOUT) {
        val response = SharedData.httpClient.get(SOURCE_URL) {
            accept(ContentType.Application.Json)
        }
        if (!response.status.isSuccess()) error("HTTP ${response.status}")
        val text = response.bodyAsText()
        val list = parse(text)
        if (list.size < MIN_EXPECTED_SCOPES) error("only ${list.size} scopes in the response")
        // only the fields we need are stored
        val compact = buildJsonArray {
            for (scope in list) addJsonObject {
                put("name", scope.name)
                put("description", scope.description)
                putJsonArray("token_types") { scope.tokenTypes.forEach { add(it) } }
            }
        }
        SharedData.json.encodeToString(JsonArray.serializer(), compact) to list
    }

    // the format of Slack's scopes.json: [{"name": "...", "description": "...", "token_types": ["Bot", "User"]}, ...]
    internal fun parse(text: String): List<KnownScope> {
        val array = SharedData.json.parseToJsonElement(text) as? JsonArray ?: error("not a JSON array")
        return array.mapNotNull { element ->
            val obj = element as? JsonObject ?: return@mapNotNull null
            val name = (obj["name"] as? JsonPrimitive)?.contentOrNull?.trim()?.lowercase()
                ?.takeIf { it.isNotEmpty() && it.length <= 100 } ?: return@mapNotNull null
            val types = (obj["token_types"] as? JsonArray).orEmpty()
                .mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim()?.lowercase()?.ifEmpty { null } }
                .toSet()
            val description = (obj["description"] as? JsonPrimitive)?.contentOrNull?.trim()?.ifEmpty { null }
            KnownScope(name, types, description)
        }
    }

    private suspend fun store(text: String, fetchedAt: Instant) {
        DatabaseManager.transaction {
            ScopeCatalogTable.upsert {
                it[ScopeCatalogTable.name] = DB_SOURCE
                it[content] = text
                it[ScopeCatalogTable.fetchedAt] = fetchedAt
            }
        }
    }

    private suspend fun loadStored(): Pair<List<KnownScope>, Instant>? {
        val row = DatabaseManager.transaction {
            ScopeCatalogTable.selectAll()
                .where { ScopeCatalogTable.name eq DB_SOURCE }
                .map { it[ScopeCatalogTable.content] to it[ScopeCatalogTable.fetchedAt] }
                .toList()
                .firstOrNull()
        } ?: return null
        return parse(row.first) to row.second
    }

    // the scopes (with their token types) of all requests we have seen, they are real scopes for sure
    private suspend fun requestedScopes(): List<KnownScope> = DatabaseManager.transaction {
        InstallRequestScopeTable.select(InstallRequestScopeTable.scope, InstallRequestScopeTable.tokenType)
            .withDistinct()
            .map { it[InstallRequestScopeTable.scope] to it[InstallRequestScopeTable.tokenType] }
            .toList()
    }
        .filter { it.first.isNotBlank() }
        .groupBy({ it.first.trim().lowercase() }, { it.second.trim().lowercase() })
        .map { (name, types) -> KnownScope(name, types.filter { it.isNotEmpty() }.toSet(), null) }
}
