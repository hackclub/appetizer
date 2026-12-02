package com.fantamomo.slack.approver.manager

import com.fantamomo.slack.approver.data.Config
import com.fantamomo.slack.approver.data.Constants.MARKETPLACE_URL
import com.fantamomo.slack.approver.data.SharedData
import com.fantamomo.slack.approver.db.AppConfigSnapshotTable
import com.fantamomo.slack.approver.model.AppMarketplaceDetails
import com.fantamomo.slack.approver.model.InstallRequestRecord
import com.fantamomo.slack.approver.model.RequestStatus
import com.fantamomo.slack.approver.utils.ExpiringCache
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.r2dbc.selectAll
import org.jetbrains.exposed.v1.r2dbc.update
import org.jetbrains.exposed.v1.r2dbc.upsert
import org.slf4j.LoggerFactory
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

// An approved app can change a lot without a new approval request, as long as its scopes stay the same:
// new slash commands (or commands that now go somewhere else), new unfurl domains, shortcuts, MCP servers, the bot
// user, the app home, ... This checks every approved app regularly and reports such changes in the thread of the
// app's most recent approved request (once, and without creating a new request).
//
// Every change has to be seen in two checks in a row before it is reported, because the (undocumented) sources
// are not always reliable (e.g. apps.about.info sometimes returns no slash commands at all).
object AppChangeManager {
    private val logger = LoggerFactory.getLogger(AppChangeManager::class.java)

    // how often an app is checked at most
    private val CHECK_INTERVAL = 3.hours

    // a seen change is confirmed this much earlier than the normal interval
    private val CONFIRM_AFTER = 10.minutes

    private const val BATCH_SIZE = 20
    private val ROUND_DELAY = 10.minutes

    // the message gets too long otherwise
    private const val MAX_REPORTED_LINES = 40

    private const val ACTION_CONFIG_CHANGED = "APP_CONFIG_CHANGED"

    private val domainRegex = Regex("""(?i)\b(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z]{2,63}\b""")

    // apps slack says do not exist anymore (deleted apps) are only checked once a day
    private val MISSING_RECHECK = 24.hours

    // apps which could not be loaded are not checked again before this (in memory, apps without a stored snapshot
    // were checked again every round before, and logged a warning every 10 minutes)
    private val backoff = ExpiringCache<String, Boolean>(maxSize = 5_000, defaultTtl = CHECK_INTERVAL)

    // deleted apps are only logged once (per start)
    private val reportedMissing: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    // app_installed is sent for every workspace an app is installed in, so the same app is only checked once in a while
    private val recentInstallChecks = ExpiringCache<String, Boolean>(maxSize = 1_000, defaultTtl = 10.minutes)

    private const val ACTION_INSTALL_RECHECK = "APP_INSTALLED_RECHECK"

    // serializes the regular check and the install recheck of the same app
    private val checkMutex = Mutex()

    private data class StoredSnapshot(
        val requestId: String,
        val snapshot: AppConfigSnapshot?,
        val pending: AppConfigSnapshot?,
        val checkedAt: Instant,
    )

    suspend fun start() {
        // startup is busy enough (and the command synchronization runs after 2 minutes, so we run after 4 minutes)
        delay(4.minutes)
        while (true) {
            try {
                checkDueApps()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.error("Failed to check approved apps for changes", e)
            }
            delay(ROUND_DELAY)
        }
    }

    private suspend fun checkDueApps() {
        val approved = InstallRequestRepository.findLatestApprovedRequestPerApp()
            .filter { it.appId.startsWith('A') }
        if (approved.isEmpty()) return

        val stored = loadSnapshots()
        val now = Clock.System.now()
        val due = approved
            .asSequence()
            .filter { record -> backoff[record.appId] == null }
            .filter { record -> stored[record.appId]?.let { now - it.checkedAt >= CHECK_INTERVAL || it.pending != null && now - it.checkedAt >= CONFIRM_AFTER } ?: true }
            .sortedBy { stored[it.appId]?.checkedAt ?: Instant.DISTANT_PAST }
            .take(BATCH_SIZE)
            .toList()
        if (due.isEmpty()) return

        logger.info("Checking ${due.size} approved apps for configuration changes")
        for (record in due) {
            try {
                checkMutex.withLock { checkApp(record, stored[record.appId]) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.error("Failed to check app ${record.appId} for changes", e)
            }
            // a little delay
            delay(3.seconds)
        }
    }

    private suspend fun loadSnapshots(): Map<String, StoredSnapshot> = DatabaseManager.transaction {
        AppConfigSnapshotTable.selectAll()
            .map {
                it[AppConfigSnapshotTable.appId] to StoredSnapshot(
                    requestId = it[AppConfigSnapshotTable.requestId],
                    snapshot = decode(it[AppConfigSnapshotTable.snapshot]),
                    pending = it[AppConfigSnapshotTable.pendingSnapshot]?.let(::decode),
                    checkedAt = it[AppConfigSnapshotTable.checkedAt],
                )
            }
            .toList()
            .toMap()
    }

    private fun decode(json: String): AppConfigSnapshot? = try {
        SharedData.json.decodeFromString(AppConfigSnapshot.serializer(), json)
    } catch (e: Exception) {
        logger.warn("Invalid stored app configuration, it is replaced: ${e.message}")
        null
    }

    private fun encode(snapshot: AppConfigSnapshot): String =
        SharedData.json.encodeToString(AppConfigSnapshot.serializer(), snapshot)

    private suspend fun fetchSnapshot(appId: String): AppConfigSnapshot? {
        val about = AppInfoManager.getAboutInfo(appId)
        // AppInfoManager logs unexpected failures itself
        val details = try {
            AppInfoManager.getAppDetails(appId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.warn("Failed to get the marketplace details of $appId: ${e.message}")
            null
        }
        val activeCommands = try {
            InstallRequestRepository.getIndexedCommands(appId).filterValues { it }.keys
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            emptySet()
        }
        return buildSnapshot(about, details, activeCommands)
    }

    private suspend fun checkApp(record: InstallRequestRecord, stored: StoredSnapshot?) {
        val appId = record.appId
        val now = Clock.System.now()
        val fetched = fetchSnapshot(appId)

        if (fetched == null) {
            if (AppInfoManager.isKnownMissing(appId)) {
                // the app was deleted (or we can not see it anymore), that is no reason for a warning
                if (reportedMissing.add(appId)) {
                    logger.info("App $appId (${record.appName}) does not exist anymore, it is only checked once a day")
                }
                backoff.put(appId, true, MISSING_RECHECK)
            } else {
                logger.warn("Could not load the configuration of $appId, trying again in $CHECK_INTERVAL")
                backoff.put(appId, true, CHECK_INTERVAL)
            }
            if (stored != null) save(appId, stored.requestId, stored.snapshot, stored.pending, now, touchUpdated = false)
            return
        }
        reportedMissing.remove(appId)

        val old = stored?.snapshot
        if (stored == null || old == null || stored.requestId != record.requestId) {
            // first time we see this approval: the approved configuration is the baseline (a newer approval reviewed
            // the app again, so it is a new baseline too)
            logger.info("Stored the configuration baseline of $appId (request ${record.requestId})")
            save(appId, record.requestId, AppConfigDiff.mergeUnknown(fetched, old), null, now)
            return
        }

        val current = AppConfigDiff.mergeUnknown(fetched, old)
        val changes = AppConfigDiff.diff(old, current)

        if (changes.isEmpty()) {
            // also stores parts that were unknown before
            save(appId, record.requestId, current, null, now, touchUpdated = current != old)
            return
        }

        if (stored.pending != current) {
            // seen for the first time, report it if it is still there in the next check
            logger.info("App $appId changed (${changes.size} changes), confirming it in the next check")
            save(appId, record.requestId, old, current, now - CHECK_INTERVAL + CONFIRM_AFTER, touchUpdated = false)
            return
        }

        if (report(record, changes)) {
            // reported, so the same changes are never reported again
            save(appId, record.requestId, current, null, now)
        } else {
            // posting failed, try again in the next round
            save(appId, record.requestId, old, current, now - CHECK_INTERVAL + CONFIRM_AFTER, touchUpdated = false)
        }
    }

    private suspend fun save(
        appId: String,
        requestId: String,
        snapshot: AppConfigSnapshot?,
        pending: AppConfigSnapshot?,
        checkedAt: Instant,
        touchUpdated: Boolean = true,
    ) {
        val now = Clock.System.now()
        DatabaseManager.transaction {
            if (snapshot == null) {
                AppConfigSnapshotTable.update({ AppConfigSnapshotTable.appId eq appId }) {
                    it[AppConfigSnapshotTable.checkedAt] = checkedAt
                }
                return@transaction
            }
            AppConfigSnapshotTable.upsert(
                onUpdateExclude = if (touchUpdated) emptyList() else listOf(AppConfigSnapshotTable.updatedAt)
            ) {
                it[AppConfigSnapshotTable.appId] = appId
                it[AppConfigSnapshotTable.requestId] = requestId
                it[AppConfigSnapshotTable.snapshot] = encode(snapshot)
                it[AppConfigSnapshotTable.pendingSnapshot] = pending?.let(::encode)
                it[AppConfigSnapshotTable.checkedAt] = checkedAt
                it[AppConfigSnapshotTable.updatedAt] = now
            }
        }
    }

    // returns false if the report could not be posted
    private suspend fun report(record: InstallRequestRecord, changes: List<AppConfigChange>): Boolean {
        val addedCommands = changes
            .filter { it.category == "Slash command" && it.kind == AppConfigChange.Kind.ADDED }
            .map { it.item }
        val conflicts = if (addedCommands.isEmpty()) emptyMap() else try {
            AppCommandManager.findCommandConflicts(record.appId, addedCommands)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            emptyMap()
        }

        val lines = changes.map { change ->
            val owner = conflicts[CommandOwnership.normalize(change.item)]
                ?.takeIf { change.category == "Slash command" && change.kind == AppConfigChange.Kind.ADDED }
            "• " + AppConfigDiff.format(change) +
                    (owner?.let { " :warning: this command is also registered by ${if (it.startsWith('A')) "<$MARKETPLACE_URL$it|$it>" else "`$it`"}" } ?: "")
        }
        val shown = lines.take(MAX_REPORTED_LINES)
        val text = buildString {
            append(":mag: *The configuration of ")
            append(if (record.reviewMessageTs == null) "<$MARKETPLACE_URL${record.appId}|${record.appName}>" else "this app")
            append(" changed* (this did not need a new approval request):\n")
            append(shown.joinToString("\n"))
            if (lines.size > shown.size) append("\n…and ${lines.size - shown.size} more")
        }

        val ts = record.reviewMessageTs
        val posted = if (ts != null) {
            SlackManager.sendTextMessage(record.reviewChannelId ?: Config.SLACK_CHANNEL_REVIEW, text, threadTs = ts)
        } else {
            SlackManager.sendTextMessage(Config.SLACK_CHANNEL_LOG, text)
        }
        if (posted == null) {
            logger.error("Failed to report the configuration changes of ${record.appId}")
            return false
        }
        logger.info("Reported ${changes.size} configuration changes of ${record.appId} (request ${record.requestId})")

        try {
            InstallRequestRepository.addHistoryNote(
                record, "BOT", ACTION_CONFIG_CHANGED, null,
                changes.joinToString("\n") { AppConfigDiff.format(it) }
            )
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // already logged, the report itself was posted
        }
        return true
    }

    // an app was installed (app_installed event, see https://docs.slack.dev/reference/events/app_installed). An installation
    // can happen with or without an app_requested before it (e.g. an approved app is installed again, or in another
    // workspace), so the whole configuration is checked again: scopes, links, unfurl domains, commands, shortcuts,
    // MCP servers, ... Changes are reported in the thread of the most recent request of the app.
    // For now we just report the changes, in the future we might uninstall the app, but this is currently not implemented.
    suspend fun onAppInstalled(appId: String, appName: String?, userId: String?, teamId: String?) {
        logger.info("App $appId (${appName ?: "unknown name"}) was installed by ${userId ?: "unknown"} in ${teamId ?: "unknown team"}")
        if (!appId.startsWith('A')) return
        if (!AppInfoManager.canBeUsed()) {
            logger.info("Can not recheck the installed app $appId, the configuration can only be loaded with a client token")
            return
        }
        if (recentInstallChecks[appId] != null) return
        recentInstallChecks[appId] = true

        val requests = InstallRequestRepository.getRequestsForApp(appId, limit = 20)
        // the most recent approval thread, otherwise the thread of the most recent request
        val record = requests.firstOrNull { it.status == RequestStatus.APPROVED && it.reviewMessageTs != null }
            ?: requests.firstOrNull { it.reviewMessageTs != null }
        if (record == null) {
            logger.info("App $appId was installed, but we have no request (with a review thread) for it, nothing to recheck against")
            return
        }

        checkMutex.withLock {
            val fetched = fetchSnapshot(appId)
            if (fetched == null) {
                logger.info("Could not load the configuration of the installed app $appId")
                return
            }
            val stored = loadSnapshots()[appId]?.takeIf { it.snapshot != null }

            val changes = buildList {
                // compared with the approved request: scopes and unfurl domains that were not part of it
                addAll(compareWithRequest(record, fetched))
                // compared with the last known configuration (commands, shortcuts, links, ...)
                if (stored?.snapshot != null) {
                    AppConfigDiff.diff(stored.snapshot, AppConfigDiff.mergeUnknown(fetched, stored.snapshot))
                        .filter { change -> none { it.category == change.category && it.item == change.item } }
                        .let { addAll(it) }
                }
            }

            val now = Clock.System.now()
            val baseline = AppConfigDiff.mergeUnknown(fetched, stored?.snapshot)
            if (changes.isEmpty()) {
                logger.info("The installed app $appId has no changes compared to request ${record.requestId}")
                if (stored == null && record.status == RequestStatus.APPROVED) save(appId, record.requestId, baseline, null, now)
                return
            }

            if (reportInstall(record, userId, changes)) {
                // the regular check must not report the same changes again
                if (record.status == RequestStatus.APPROVED) save(appId, record.requestId, baseline, null, now)
            }
        }
    }

    // scopes and unfurl domains the app has now, which were not in the request. Pure, so it can be tested
    internal fun compareWithRequest(record: InstallRequestRecord, current: AppConfigSnapshot): List<AppConfigChange> = buildList {
        // all requested scopes (apps.about.info shows the configured scopes, so optional scopes that were left out of
        // the approval are still listed there, they are not new)
        val requested = record.scopes.mapTo(mutableSetOf()) { "${it.tokenType.trim().lowercase()}:${it.name.trim().lowercase()}" }
        current.scopes
            ?.filter { it.lowercase() !in requested }
            ?.sorted()
            ?.forEach { add(AppConfigChange("Scope (not in the request)", AppConfigChange.Kind.ADDED, it)) }

        val requestedDomains = requestedUnfurlDomains(record)
        // without the descriptions of the link scopes we do not know the requested domains
        if (requestedDomains != null) {
            current.unfurlDomains
                ?.filter { it.lowercase() !in requestedDomains }
                ?.sorted()
                ?.forEach { add(AppConfigChange("Unfurl domain", AppConfigChange.Kind.ADDED, it)) }
        }
    }

    // the unfurl domains of a request (they are only in the descriptions of the links scopes), null if unknown
    internal fun requestedUnfurlDomains(record: InstallRequestRecord): Set<String>? {
        val linkScopes = record.scopeDescriptions.filterKeys { it.name.startsWith("links", ignoreCase = true) }
        if (linkScopes.isEmpty()) {
            // a request without links scopes has no unfurl domains
            return if (record.scopes.none { it.name.startsWith("links", ignoreCase = true) }) emptySet() else null
        }
        return linkScopes.values.flatMap { description -> domainRegex.findAll(description).map { it.value.lowercase() } }.toSet()
    }

    private suspend fun reportInstall(record: InstallRequestRecord, installedBy: String?, changes: List<AppConfigChange>): Boolean {
        val lines = changes.map { "• " + AppConfigDiff.format(it) }
        val shown = lines.take(MAX_REPORTED_LINES)
        val who = installedBy?.let { " by <@$it>" } ?: ""
        val text = buildString {
            append(":inbox_tray: *This app was installed$who and differs from what was reviewed:*\n")
            append(shown.joinToString("\n"))
            if (lines.size > shown.size) append("\n…and ${lines.size - shown.size} more")
        }
        val ts = record.reviewMessageTs ?: return false
        val posted = SlackManager.sendTextMessage(record.reviewChannelId ?: Config.SLACK_CHANNEL_REVIEW, text, threadTs = ts)
        if (posted == null) {
            logger.error("Failed to report the changes of the installed app ${record.appId}")
            return false
        }
        logger.info("Reported ${changes.size} changes of the installed app ${record.appId} (request ${record.requestId})")
        try {
            InstallRequestRepository.addHistoryNote(record, "BOT", ACTION_INSTALL_RECHECK, null, changes.joinToString("\n") { AppConfigDiff.format(it) })
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // already logged, the report itself was posted
        }
        return true
    }

    // builds the configuration out of apps.about.info, the marketplace page and the commands we know are owned by the
    // app (from client.appCommands / commands_changed). Null if we know nothing. Pure, so it can be tested
    internal fun buildSnapshot(
        about: JsonObject?,
        details: AppMarketplaceDetails?,
        activeCommands: Set<String>,
    ): AppConfigSnapshot? {
        if (about == null && details == null) return null

        val scopesInfo = about?.get("scope_info")?.let { scopeInfo ->
            (scopeInfo as? JsonObject)?.values
                ?.flatMap { (((it as? JsonObject)?.get("secondary_groups")) as? JsonObject)?.values.orEmpty() }
                ?.flatMap { ((it as? JsonObject)?.get("scopes_info") as? JsonArray) ?: JsonArray(emptyList()) }
                ?.filterIsInstance<JsonObject>()
        }

        val scopes = scopesInfo?.flatMapTo(sortedSetOf()) { info ->
            val tokenType = info.string("token_type") ?: "unknown"
            ((info["scopes"] as? JsonArray) ?: JsonArray(emptyList())).mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.let { scope -> "$tokenType:$scope" } }
        }

        val unfurlDomains = scopesInfo
            ?.filter { info -> ((info["scopes"] as? JsonArray) ?: JsonArray(emptyList())).any { (it as? JsonPrimitive)?.contentOrNull?.startsWith("links") == true } }
            ?.flatMap { info -> domainRegex.findAll(info.string("description").orEmpty()).map { it.value.lowercase() } }
            ?.toSortedSet()

        val commands = buildMap {
            for (name in activeCommands) put(CommandOwnership.normalize(name), AppConfigSnapshot.CommandConfig())
            ((about?.get("slash_commands") as? JsonArray) ?: JsonArray(emptyList())).mapNotNull { it as? JsonObject }.forEach { command ->
                val name = command.string("name")?.let(CommandOwnership::normalize) ?: return@forEach
                val previous = get(name)
                put(
                    name, AppConfigSnapshot.CommandConfig(
                        description = command.string("description").orEmpty().ifBlank { previous?.description.orEmpty() },
                        usageHint = command.string("usage_hint").orEmpty().ifBlank { previous?.usageHint.orEmpty() },
                        url = previous?.url,
                    )
                )
            }
            details?.commands?.forEach { command ->
                val name = CommandOwnership.normalize(command.name)
                val previous = get(name)
                put(
                    name, AppConfigSnapshot.CommandConfig(
                        description = previous?.description?.ifBlank { null } ?: command.description,
                        usageHint = previous?.usageHint?.ifBlank { null } ?: command.usageHint,
                        url = command.url ?: previous?.url,
                    )
                )
            }
        }

        val aboutShortcuts = about?.get("shortcuts") as? JsonObject
        fun shortcuts(key: String, fromDetails: List<com.fantamomo.slack.approver.model.AppShortcut>?): Map<String, String>? {
            val fromAbout = (aboutShortcuts?.get(key) as? JsonArray)?.filterIsInstance<JsonObject>()?.associate { shortcut ->
                val name = shortcut.string("name") ?: "Unnamed"
                (shortcut.string("callback_id")?.takeIf { it.isNotBlank() } ?: name) to name
            }
            return fromAbout ?: fromDetails?.associate { (it.callbackId ?: it.name) to it.name }
        }

        val mcpServers = when {
            about != null && about["mcp_servers"] is JsonArray -> (about["mcp_servers"] as JsonArray)
                .filterIsInstance<JsonObject>()
                .associate { (it.string("name") ?: "Unnamed") to it.string("url").orEmpty() }

            details != null -> details.mcpServers.associate { it.name to it.url.orEmpty() }
            // apps.about.info returns null if the app has none
            about != null -> emptyMap()
            else -> null
        }

        val features = about?.let {
            val home = it["app_home_metadata"] as? JsonObject
            buildMap {
                fun flag(name: String, obj: JsonObject?, key: String) {
                    (obj?.get(key) as? JsonPrimitive)?.booleanOrNull?.let { value -> put(name, value) }
                }
                flag("App home tab", home, "home_tab_enabled")
                flag("Messages tab", home, "messages_tab_enabled")
                flag("Messages tab read only", home, "messages_tab_read_only_enabled")
                flag("AI app", it, "is_ai_app")
                flag("Agent app", it, "is_agent_app")
                flag("Calls app", it, "is_calls_app")
                flag("Org ready", it, "is_org_ready_app")
                flag("Workflow app", it, "is_workflow_app")
                flag("Token rotation", it, "security_token_rotation_enabled")
            }
        }

        return AppConfigSnapshot(
            name = about?.string("name") ?: details?.name,
            description = about?.string("description"),
            homeUrl = about?.string("home_url"),
            supportUrl = about?.string("support_url"),
            privacyUrl = about?.string("privacy_link"),
            botUsername = ((about?.get("app_user") as? JsonObject)?.string("username")) ?: details?.botUsername,
            commands = commands,
            unfurlDomains = unfurlDomains,
            scopes = scopes,
            globalShortcuts = shortcuts("global_shortcuts", details?.globalShortcuts),
            messageShortcuts = shortcuts("message_shortcuts", details?.messageShortcuts),
            mcpServers = mcpServers,
            features = features,
        )
    }

    private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull
}
