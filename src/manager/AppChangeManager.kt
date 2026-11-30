package com.fantamomo.slack.approver.manager

import com.fantamomo.slack.approver.data.Config
import com.fantamomo.slack.approver.data.Constants.MARKETPLACE_URL
import com.fantamomo.slack.approver.data.SharedData
import com.fantamomo.slack.approver.db.AppConfigSnapshotTable
import com.fantamomo.slack.approver.model.AppMarketplaceDetails
import com.fantamomo.slack.approver.model.InstallRequestRecord
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.toList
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

    private data class StoredSnapshot(
        val requestId: String,
        val snapshot: AppConfigSnapshot?,
        val pending: AppConfigSnapshot?,
        val checkedAt: Instant,
    )

    suspend fun start() {
        // startup is busy enough
        delay(2.minutes)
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
            .filter { record -> stored[record.appId]?.let { now - it.checkedAt >= CHECK_INTERVAL || it.pending != null && now - it.checkedAt >= CONFIRM_AFTER } ?: true }
            .sortedBy { stored[it.appId]?.checkedAt ?: Instant.DISTANT_PAST }
            .take(BATCH_SIZE)
        if (due.isEmpty()) return

        logger.info("Checking ${due.size} approved apps for configuration changes")
        for (record in due) {
            try {
                checkApp(record, stored[record.appId])
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.error("Failed to check app ${record.appId} for changes", e)
            }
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
        val details = try {
            AppInfoManager.getAppDetails(appId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.warn("Failed to get the marketplace details of $appId", e)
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
            logger.warn("Could not load the configuration of $appId, trying again later")
            if (stored != null) save(appId, stored.requestId, stored.snapshot, stored.pending, now, touchUpdated = false)
            return
        }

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
