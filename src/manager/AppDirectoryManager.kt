package com.fantamomo.slack.approver.manager

import com.fantamomo.slack.approver.data.Config
import com.fantamomo.slack.approver.data.RateLimits
import com.fantamomo.slack.approver.data.SharedData
import com.fantamomo.slack.approver.model.InstalledAppEntry
import com.fantamomo.slack.approver.model.ManagerApp
import com.fantamomo.slack.approver.model.OrgDecision
import com.fantamomo.slack.approver.model.OrgDecisionStatus
import com.fantamomo.slack.approver.model.UserInstalledApps
import com.fantamomo.slack.approver.slack.SlackClientSession
import com.fantamomo.slack.approver.slack.SlackClientSession.sessionCookie
import com.fantamomo.slack.approver.utils.RateLimitAvoider
import io.ktor.client.request.*
import io.ktor.client.request.forms.*
import io.ktor.client.statement.*
import io.ktor.http.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.*
import org.slf4j.LoggerFactory
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.time.measureTime

// Keeps two lists of Slack in memory, which can not be asked for a single app:
// 1. admin.apps.installed.list (undocumented, client token): every installed app, with the declared scopes, flags and
//    - most important - whether the app is managed by another app (e.g. ChatGPT, Vercel or Superagent create Slack
//    apps for their users through the manifest API, those apps are "managed" by the creating app)
// 2. admin.apps.approved.list / admin.apps.restricted.list (user token): the decisions of the organisation as Slack
//    has them, including decisions made directly in the admin settings (outside this bot)
//
// Both are synced in the background (the installed list has thousands of entries), lookups only read the snapshot.
// The same approach is used by app-radar (AppDirectoryManager) and slack-apps-info (collector.ts).
object AppDirectoryManager {
    private val logger = LoggerFactory.getLogger(AppDirectoryManager::class.java)

    private const val SLACK_API = "https://slack.com/api"

    private val SYNC_INTERVAL = 30.minutes

    // the installed list is large, smaller pages keep the memory low (each page is parsed completely)
    private const val PAGE_SIZE = 200
    private const val MAX_PAGES = 200
    private const val MAX_ATTEMPTS = 3
    private val PAGE_DELAY = 500.milliseconds
    private val TEMPORARY_ERRORS = setOf("internal_error", "fatal_error", "service_unavailable", "request_timeout")

    // the snapshots are replaced as a whole, readers never see a half synced list
    @Volatile
    private var installed: Map<String, InstalledAppEntry> = emptyMap()

    // lower case name -> ids, used to find the id of a manager app (the list only has its name)
    @Volatile
    private var idsByName: Map<String, List<String>> = emptyMap()

    @Volatile
    private var decisions: Map<String, OrgDecision> = emptyMap()

    @Volatile
    var installedSyncedAt: Instant? = null
        private set

    @Volatile
    var decisionsSyncedAt: Instant? = null
        private set

    // the installed list needs the client token, the decisions only the user token (admin.apps:read)
    fun canListInstalled() = SharedData.validClientTokens

    fun installedApp(appId: String): InstalledAppEntry? = installed[appId]

    // the ids of all installed apps (the last synced snapshot)
    fun installedAppIds(): Set<String> = installed.keys

    fun decision(appId: String): OrgDecision? = decisions[appId]

    // the resolution was cleared (admin.apps.clearResolution), so the app is neither approved nor restricted anymore.
    // Removed right away, otherwise the old decision is shown until the next sync
    fun forgetDecision(appId: String) {
        decisions = decisions - appId
    }

    fun isInstalledListLoaded() = installedSyncedAt != null

    fun isDecisionListLoaded() = decisionsSyncedAt != null

    // the installed apps which are managed by the given manager app (the list only knows the name of the manager)
    fun appsManagedBy(managerName: String): List<InstalledAppEntry> {
        val name = managerName.trim().lowercase()
        if (name.isEmpty()) return emptyList()
        return installed.values.filter { it.managerAppName?.trim()?.lowercase() == name }.sortedBy { it.name.lowercase() }
    }

    // the id of an installed app with exactly this name, null if there is none or the name is ambiguous
    fun appIdByName(name: String): String? = idsByName[name.trim().lowercase()]?.singleOrNull()

    // Combines what we know about the manager of an app: the id comes from the app request (manager_app_id),
    // the name from the installed list (manager_app_name). Each one is used to find the other.
    suspend fun resolveManager(appId: String?, managerAppId: String?): ManagerApp? {
        val entry = appId?.let { installed[it] }
        val id = managerAppId?.trim()?.takeIf { isManagerAppId(it) }
            ?: entry?.managerAppName?.let { appIdByName(it) }
        val name = id?.let { installed[it]?.name }
            ?: entry?.managerAppName
            ?: id?.let { knownName(it) }
        if (id == null && name == null) return if (entry?.isManaged == true) ManagerApp(null, null) else null
        return ManagerApp(id, name?.trim()?.takeIf { it.isNotEmpty() })
    }

    // the name of an app we have seen a request for (manager apps like ChatGPT are usually requested themselves)
    private suspend fun knownName(appId: String): String? = try {
        InstallRequestRepository.getLatestAppName(appId)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        logger.debug("Could not load the name of app {}", appId, e)
        null
    }

    suspend fun start() {
        // the startup is CPU intense (and AppCommandManager starts after 2 minutes), the lists are not urgent
        delay(3.minutes)
        while (true) {
            val duration = measureTime {
                try {
                    sync()
                } catch (e: Exception) {
                    if (e is CancellationException) currentCoroutineContext().ensureActive()
                    logger.error("Syncing the app directory failed", e)
                }
            }
            delay((SYNC_INTERVAL - duration).coerceAtLeast(1.minutes))
        }
    }

    suspend fun sync() {
        if (canListInstalled()) syncInstalled()
        syncDecisions()
    }

    // ---- admin.apps.installed.list ----

    private suspend fun syncInstalled() {
        val result = HashMap<String, InstalledAppEntry>()
        // scope names repeat thousands of times, sharing the strings keeps the snapshot small
        val strings = HashMap<String, String>()
        val complete = forEachEntry(
            method = "admin.apps.installed.list",
            key = "apps",
            limiter = RateLimits.ADMIN_APPS_INSTALLED_LIST,
            params = mapOf("legacy_integrations" to "false"),
            client = true,
        ) { app ->
            parseInstalled(app, strings)?.let { result[it.id] = it }
        }
        if (result.isEmpty()) {
            logger.warn("admin.apps.installed.list returned no apps, keeping the old list")
            return
        }
        // an incomplete list must not make apps disappear, so the old entries are kept for the missing ones
        val merged = if (complete) result else installed + result
        installed = merged
        idsByName = merged.values.groupBy({ it.name.trim().lowercase() }, { it.id })
        installedSyncedAt = Clock.System.now()
        logger.info(
            "Synced {} installed apps ({} managed by other apps){}",
            merged.size, merged.values.count { it.isManaged }, if (complete) "" else " (incomplete)"
        )
    }

    internal fun parseInstalled(app: JsonObject, strings: MutableMap<String, String> = HashMap()): InstalledAppEntry? {
        val id = app.string("id")?.takeIf { it.startsWith("A") } ?: return null
        fun list(key: String) = (app[key] as? JsonArray).orEmpty()
            .mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.takeIf { s -> s.isNotBlank() } }
            .map { strings.getOrPut(it) { it } }
        val managed = app.flag("is_managed_by_manager_app")
        return InstalledAppEntry(
            id = id,
            name = app.string("name")?.take(100) ?: id,
            isManaged = managed,
            // slack sometimes leaves the name out, the flag alone is still worth showing
            managerAppName = if (managed) app.string("manager_app_name")?.trim()?.take(100)?.ifEmpty { null } else null,
            declaredBotScopes = list("declared_bot_scopes"),
            declaredUserScopes = list("declared_user_scopes"),
            socketMode = app.flag("socket_mode_enabled"),
            mcpEnabled = app.flag("is_mcp_enabled"),
            isDirectoryApproved = app.flag("is_app_directory_approved"),
            createdAt = app.long("date_create"),
            functionCount = (app["functions"] as? JsonArray)?.size ?: 0,
            workflowCount = (app["workflows"] as? JsonArray)?.size ?: 0,
        )
    }

    // The apps one user installed: admin.apps.installed.list filtered with user_id (what Slack's own member profile
    // shows). Asked on demand, the list of one user is short. Null if it could not be loaded at all
    suspend fun installedAppsForUser(userId: String): UserInstalledApps? {
        if (!canListInstalled()) return null
        val result = LinkedHashMap<String, InstalledAppEntry>()
        val complete = forEachEntry(
            method = "admin.apps.installed.list",
            key = "apps",
            limiter = RateLimits.ADMIN_APPS_INSTALLED_LIST,
            params = mapOf("legacy_integrations" to "false", "user_id" to userId),
            client = true,
        ) { app ->
            parseInstalled(app)?.let { result[it.id] = it }
        }
        if (!complete && result.isEmpty()) return null
        return UserInstalledApps(result.values.toList(), complete)
    }

    // ---- admin.apps.approved.list / admin.apps.restricted.list ----

    private suspend fun syncDecisions() {
        val enterpriseId = runCatching { SharedData.enterpriseId }.getOrNull() ?: return
        val result = HashMap<String, OrgDecision>()
        var complete = true
        for ((status, method, key, limiter) in listOf(
            DecisionList(OrgDecisionStatus.APPROVED, "admin.apps.approved.list", "approved_apps", RateLimits.ADMIN_APPS_APPROVED_LIST),
            DecisionList(OrgDecisionStatus.RESTRICTED, "admin.apps.restricted.list", "restricted_apps", RateLimits.ADMIN_APPS_RESTRICTED_LIST),
        )) {
            complete = forEachEntry(method, key, limiter, mapOf("enterprise_id" to enterpriseId), client = false) { entry ->
                parseDecision(entry, status)?.let { (id, decision) -> result[id] = decision }
            } && complete
        }
        if (!complete && result.isEmpty()) return
        decisions = if (complete) result else decisions + result
        decisionsSyncedAt = Clock.System.now()
        logger.info(
            "Synced {} approved and {} restricted apps{}",
            result.values.count { it.status == OrgDecisionStatus.APPROVED },
            result.values.count { it.status == OrgDecisionStatus.RESTRICTED },
            if (complete) "" else " (incomplete)"
        )
    }

    private data class DecisionList(
        val status: OrgDecisionStatus,
        val method: String,
        val key: String,
        val limiter: RateLimitAvoider,
    )

    internal fun parseDecision(entry: JsonObject, status: OrgDecisionStatus): Pair<String, OrgDecision>? {
        val id = (entry["app"] as? JsonObject)?.string("id")?.takeIf { it.startsWith("A") } ?: return null
        val resolver = entry["last_resolved_by"] as? JsonObject
        return id to OrgDecision(
            status = status,
            resolvedBy = resolver?.string("actor_id"),
            resolvedByType = resolver?.string("actor_type"),
            resolvedAt = entry.long("date_updated")?.takeIf { it > 0 },
            scopeCount = (entry["scopes"] as? JsonArray)?.size ?: 0,
            domains = (entry["domains"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.take(50),
        )
    }

    // ---- paging ----

    // calls block for every entry of every page, returns false if the list could not be read completely
    private suspend fun forEachEntry(
        method: String,
        key: String,
        limiter: RateLimitAvoider,
        params: Map<String, String>,
        client: Boolean,
        block: (JsonObject) -> Unit,
    ): Boolean {
        var cursor: String? = null
        val cursors = HashSet<String>()
        repeat(MAX_PAGES) {
            val page = fetchPage(method, limiter, params, cursor, client) ?: return false
            for (entry in (page[key] as? JsonArray).orEmpty()) {
                if (entry is JsonObject) block(entry)
            }
            val next = (page["response_metadata"] as? JsonObject)?.string("next_cursor")?.takeIf { it.isNotBlank() }
                ?: return true
            if (!cursors.add(next)) {
                logger.warn("{} returned the same cursor twice, stopping", method)
                return false
            }
            cursor = next
            delay(PAGE_DELAY)
        }
        logger.warn("{} has more than {} pages, stopping", method, MAX_PAGES)
        return false
    }

    // one page, retried when slack is rate limiting or has a temporary problem. Null if it failed for good
    private suspend fun fetchPage(
        method: String,
        limiter: RateLimitAvoider,
        params: Map<String, String>,
        cursor: String?,
        client: Boolean,
    ): JsonObject? {
        repeat(MAX_ATTEMPTS) { attempt ->
            // the installed list needs the workspace client token, the decisions the user token
            val session = if (client) SlackClientSession.sessionFor(method) ?: return null else null
            val retryAfter: Duration = try {
                val response = limiter.withLimit(low = true) {
                    // the token is sent in the body, so it never ends up in a log or proxy (like the request url)
                    SharedData.httpClient.submitForm(
                        url = "$SLACK_API/$method",
                        formParameters = Parameters.build {
                            if (session != null) append("token", SlackClientSession.token(session)!!)
                            append("limit", PAGE_SIZE.toString())
                            params.forEach { (k, v) -> append(k, v) }
                            cursor?.let { append("cursor", it) }
                        }
                    ) {
                        if (session != null) {
                            sessionCookie()
                        } else {
                            bearerAuth(Config.SLACK_USER_TOKEN)
                        }
                    }
                }
                val wait = response.headers[HttpHeaders.RetryAfter]?.toLongOrNull()?.seconds
                if (response.status == HttpStatusCode.TooManyRequests) {
                    wait ?: 30.seconds
                } else if (!response.status.isSuccess()) {
                    logger.warn("{} returned {}", method, response.status)
                    if (response.status.value >= 500) 5.seconds else return null
                } else {
                    val text = response.bodyAsText()
                    if (text.trimStart().startsWith("<")) {
                        // the login page instead of json: the client token or cookie is not valid anymore
                        logger.warn("{} returned HTML instead of JSON, the client session is probably expired", method)
                        return null
                    }
                    val json = SharedData.json.parseToJsonElement(text).jsonObject
                    if (json["ok"]?.jsonPrimitive?.booleanOrNull == true) return json
                    val error = json.string("error")
                    val next = session?.let { SlackClientSession.switchFor(method, it, error) }
                    when {
                        // the other client token is used in the next attempt
                        next != null -> {
                            SlackClientSession.remember(method, next)
                            Duration.ZERO
                        }
                        error == "ratelimited" -> wait ?: 30.seconds
                        error in TEMPORARY_ERRORS -> 5.seconds
                        else -> {
                            logger.warn("{} failed: {}", method, error)
                            return null
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.warn("{} failed (attempt {})", method, attempt + 1, e)
                5.seconds
            }
            delay(retryAfter)
        }
        logger.warn("{} failed {} times, giving up for now", method, MAX_ATTEMPTS)
        return null
    }

    private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull
    private fun JsonObject.flag(key: String): Boolean = (this[key] as? JsonPrimitive)?.booleanOrNull == true
    private fun JsonObject.long(key: String): Long? =
        (this[key] as? JsonPrimitive)?.let { it.longOrNull ?: it.contentOrNull?.toLongOrNull() }
}

private val MANAGER_APP_ID = Regex("^A[A-Z0-9]{2,19}$")

// manager_app_id comes from slack, but is stored and rendered, so only real app ids are accepted
internal fun isManagerAppId(value: String?): Boolean = value != null && MANAGER_APP_ID.matches(value)
