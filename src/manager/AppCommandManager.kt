package com.fantamomo.slack.approver.manager

import com.fantamomo.slack.approver.data.SharedData
import com.fantamomo.slack.approver.db.AppCommandsTable
import com.fantamomo.slack.approver.model.SlashCommand
import com.fantamomo.slack.approver.slack.SlackClientSession
import com.fantamomo.slack.approver.slack.SlackClientSession.sessionCookie
import io.ktor.client.plugins.websocket.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.utils.io.*
import io.ktor.websocket.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.associate
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.toSet
import kotlinx.io.buffered
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import kotlinx.serialization.json.io.decodeFromSource
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.neq
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.r2dbc.upsert
import org.jetbrains.exposed.v1.r2dbc.batchUpsert
import org.jetbrains.exposed.v1.r2dbc.select
import org.jetbrains.exposed.v1.r2dbc.selectAll
import org.jetbrains.exposed.v1.r2dbc.update
import org.slf4j.LoggerFactory
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

object AppCommandManager {
    private val logger = LoggerFactory.getLogger(AppCommandManager::class.java)

    private const val CORE = "CORE"
    private const val CLIENT_WEBSOCKET_URL = "wss://wss-primary.slack.com/"
    private const val APP_COMMANDS = "client.appCommands"

    @Serializable
    private data class Response(
        val ok: Boolean,
        val commands: List<ResponseCommand>? = null,
        val error: String? = null,
        // when slack created this (cached) snapshot, in seconds
        val cache_ts: JsonElement? = null
    )

    @Suppress("PropertyName")
    @Serializable
    private data class ResponseCommand(
        val name: String,
        val canonical_name: String? = null,
        val name_normalized: String? = null,
        val type: String? = null,
        val app: String? = null
    )

    fun isValid(): Boolean = SharedData.validClientTokens

    private fun requireValid() {
        require(isValid()) { "AppCommandManager requires valid Slack client token" }
    }

    @OptIn(ExperimentalSerializationApi::class)
    suspend fun start() {
        requireValid()
        // a switch to the other token is tried right away, but only once in a row (both tokens could refuse)
        var switched = false
        while (true) {
            var retryNow = false
            try {
                val session = SlackClientSession.sessionFor(APP_COMMANDS)
                    ?: error("No client token for $APP_COMMANDS")
                // the client.appCommand api is really confusing:
                // slack commands are not namespaced, so if multiply apps register the same command
                // the most recently installed app takes precedence (see https://docs.slack.dev/interactivity/implementing-slash-commands#naming_your_command)
                // the problem is that this api does not reflect that, often it tells that command X is owned by App Y
                // but App Z was the last installation and every execution of X goes to Z
                // you even can see that if you install two apps with the same command,
                // Slack will still show the first app in the command completion
                // the fix: listenForCommandChanges (the 'commands_changed' events name the real owner) and the ownership
                // from those events is trusted over this snapshot (see CommandOwnership)
                val response = SharedData.httpClient.get("https://slack.com/api/$APP_COMMANDS") {
                    parameter("token", SlackClientSession.token(session))
                    sessionCookie()
                }

                // doing it this way because the response from slack it currently around 4 MB and there it no way to limit it
                val decodedResponse = SharedData.json.decodeFromSource<Response>(
                    response.bodyAsChannel().asSource().buffered()
                )
                if (!decodedResponse.ok) {
                    // the response is streamed, so it is not sent again here: the next round uses the other token
                    val next = SlackClientSession.switchFor(APP_COMMANDS, session, decodedResponse.error)
                    if (next != null && !switched) {
                        logger.info("$APP_COMMANDS does not work with the ${session.name.lowercase()} client token (${decodedResponse.error}), trying the ${next.name.lowercase()} one")
                        SlackClientSession.remember(APP_COMMANDS, next)
                        retryNow = true
                    } else {
                        logger.error("Failed to fetch commands from Slack: ${decodedResponse.error}")
                    }
                } else {
                    val commands = decodedResponse.commands

                    if (commands == null) {
                        logger.error("Slack returned no commands field; skipping synchronization")
                    } else {
                        val snapshotTime = decodedResponse.cache_ts
                            ?.let { it as? JsonPrimitive }
                            ?.contentOrNull
                            ?.toDoubleOrNull()
                            ?.let { Instant.fromEpochMilliseconds((it * 1000).toLong()) }
                        syncCommands(commands, snapshotTime)
                    }
                }
            } catch (e: Exception) {
                logger.error("Failed to fetch commands", e)
            }
            switched = retryNow
            if (!retryNow) delay(30.minutes)
        }
    }

    private suspend fun syncCommands(commands: List<ResponseCommand>, snapshotTime: Instant?) {
        var ignoredCommands = 0

        val normalizedCommands = commands.mapNotNull { command ->
            when (command.type) {
                "app" if command.app == null -> {
                    logger.error("App command without app: $command")
                    null
                }

                "core" if command.app != null -> {
                    logger.error("Core command with app: $command")
                    null
                }

                null -> {
                    // this is new, type can be none existing in the response
                    if (command.app == null && command.name_normalized == null && command.canonical_name == null) {
                        // I think this happens when an app is deleted, but i don't know, because it is new
                        ignoredCommands++
                        return@mapNotNull null
                    } else {
                        logger.warn("Command with unknown type but with other properties: $command")
                        ignoredCommands++
                        return@mapNotNull null
                    }
                }

                "custom", "service" -> {
                    // I have absolutely no idea what those commands do and why they exist
                    ignoredCommands++
                    return@mapNotNull null
                }

                !in setOf("app", "core") -> {
                    logger.error("Unknown command type: ${command.type}")
                    null
                }

                else -> command
            }
        }

        if (normalizedCommands.size != commands.size && normalizedCommands.size != (commands.size - ignoredCommands)) {
            logger.error("Invalid command snapshot; skipping synchronization")
            return
        }
        val snapshot: Map<String, List<String>> = normalizedCommands
            .groupBy({ CommandOwnership.normalize(it.name) }, { it.app ?: CORE })

        val duplicated = snapshot.count { it.value.distinct().size > 1 }
        if (duplicated > 0) logger.info("The command snapshot lists $duplicated commands for more than one app")

        DatabaseManager.transaction {
            val rows = AppCommandsTable.selectAll().map { it.toOwnerRow() }.toList()
            val plan = CommandOwnership.reconcileSnapshot(rows, snapshot, snapshotTime)
            val now = Clock.System.now()

            if (plan.removed.isNotEmpty()) {
                AppCommandsTable.update({
                    (AppCommandsTable.command inList plan.removed) and (AppCommandsTable.active eq true)
                }) {
                    it[active] = false
                    it[updatedAt] = now
                }
                logger.info("Deactivated ${plan.removed.size} commands")
            }

            val currentOwners = rows.filter { it.active }.groupBy { CommandOwnership.normalize(it.command) }
            var changed = 0
            for ((command, owner) in plan.owners) {
                val activeRows = currentOwners[command].orEmpty()
                // already exactly the planned owner, nothing to do
                if (activeRows.size == 1 && activeRows[0].app == owner && activeRows[0].command == command) continue
                changed++

                // only one active owner per command
                AppCommandsTable.update({
                    (AppCommandsTable.command eq command) and (AppCommandsTable.app neq owner) and (AppCommandsTable.active eq true)
                }) {
                    it[active] = false
                    it[updatedAt] = now
                }
                val ownerRow = activeRows.find { it.app == owner }
                AppCommandsTable.upsert {
                    it[AppCommandsTable.command] = command
                    it[app] = owner
                    it[active] = true
                    // an event ownership stays an event ownership
                    it[ownerSource] = (ownerRow?.source ?: CommandOwnerSource.SNAPSHOT).value
                    it[updatedAt] = ownerRow?.updatedAt ?: now
                }
            }
            logger.info("Synchronized ${plan.owners.size} active commands ($changed changed)")
        }
    }

    private fun ResultRow.toOwnerRow() = CommandOwnerRow(
        command = this[AppCommandsTable.command],
        app = this[AppCommandsTable.app],
        active = this[AppCommandsTable.active],
        source = CommandOwnerSource.of(this[AppCommandsTable.ownerSource]),
        updatedAt = this[AppCommandsTable.updatedAt],
    )

    // listens on the client websocket for 'commands_changed', which tells us who really owns a command now.
    // This is the approach of https://github.com/iauu/kasu (src/handlers/slash_cmd_event.rs)
    suspend fun listenForCommandChanges() {
        requireValid()
        var reconnectUrl: String? = null
        var failures = 0
        while (true) {
            val token = SlackClientSession.sessionFor(SlackClientSession.WEBSOCKET)?.let { SlackClientSession.token(it) }
                ?: error("No client token for the client websocket")
            val url = reconnectUrl ?: "$CLIENT_WEBSOCKET_URL?token=${token.encodeURLParameter()}"
            reconnectUrl = null
            try {
                SharedData.httpClient.webSocket(url, request = { sessionCookie() }) {
                    logger.info("Connected to the Slack client websocket, listening for command changes")
                    failures = 0
                    val pinger = launch {
                        var id = 0
                        while (true) {
                            delay(30.seconds)
                            send(Frame.Text("""{"type":"ping","id":${++id}}"""))
                        }
                    }
                    try {
                        for (frame in incoming) {
                            if (frame !is Frame.Text) continue
                            val event = try {
                                SharedData.json.parseToJsonElement(frame.readText()) as? JsonObject
                            } catch (_: Exception) {
                                null
                            } ?: continue

                            when (event["type"]?.jsonPrimitive?.contentOrNull) {
                                "reconnect_url" -> reconnectUrl = event["url"]?.jsonPrimitive?.contentOrNull
                                "commands_changed" -> try {
                                    handleCommandsChanged(event)
                                } catch (e: kotlinx.coroutines.CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    logger.error("Failed to handle commands_changed event", e)
                                }

                                "goodbye" -> break
                            }
                        }
                    } finally {
                        pinger.cancel()
                    }
                }
                logger.warn("The Slack client websocket was closed, reconnecting")
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                failures++
                // the url contains the token, so never log the message as it is
                logger.warn(
                    "Slack client websocket failed ($failures): ${e::class.simpleName}: ${
                        e.message?.replace(token, "<token>")
                    }"
                )
            }
            // a failed reconnect url is never used again (it is reset above)
            delay((1L shl failures.coerceAtMost(8)).seconds.coerceAtMost(5.minutes))
        }
    }

    internal data class CommandChange(val command: String, val app: String)

    // parses a 'commands_changed' event, only app commands are relevant
    internal fun parseCommandsChanged(event: JsonObject): Pair<List<CommandChange>, List<CommandChange>> {
        fun JsonElement?.changes() = (this as? JsonArray).orEmpty().mapNotNull { element ->
            val entry = element as? JsonObject ?: return@mapNotNull null
            val type = entry["type"]?.jsonPrimitive?.contentOrNull
            if (type != null && type != "app") return@mapNotNull null
            val name = entry["name"]?.jsonPrimitive?.contentOrNull?.takeIf { it.startsWith('/') }
                ?: return@mapNotNull null
            val app = entry["app"]?.jsonPrimitive?.contentOrNull?.takeIf { it.startsWith('A') }
                ?: return@mapNotNull null
            CommandChange(CommandOwnership.normalize(name), app)
        }
        return event["commands_updated"].changes() to event["commands_removed"].changes()
    }

    private suspend fun handleCommandsChanged(event: JsonObject) {
        val (updated, removed) = parseCommandsChanged(event)
        if (updated.isEmpty() && removed.isEmpty()) return
        val now = Clock.System.now()

        DatabaseManager.transaction {
            for ((command, app) in updated) {
                // the app which registered it last owns it, every other app loses it
                AppCommandsTable.update({
                    (AppCommandsTable.command eq command) and (AppCommandsTable.app neq app) and (AppCommandsTable.active eq true)
                }) {
                    it[active] = false
                    it[updatedAt] = now
                }
                AppCommandsTable.upsert {
                    it[AppCommandsTable.command] = command
                    it[AppCommandsTable.app] = app
                    it[active] = true
                    it[ownerSource] = CommandOwnerSource.EVENT.value
                    it[updatedAt] = now
                }
            }
            for ((command, app) in removed) {
                // we don't know who gets it now (if anybody), the next snapshot will tell us
                AppCommandsTable.update({ (AppCommandsTable.command eq command) and (AppCommandsTable.app eq app) }) {
                    it[active] = false
                    it[ownerSource] = CommandOwnerSource.EVENT.value
                    it[updatedAt] = now
                }
            }
        }
        logger.info(
            "Command changes from Slack: updated ${updated.joinToString { "${it.command} (${it.app})" }}; " +
                    "removed ${removed.joinToString { "${it.command} (${it.app})" }}"
        )
    }

    suspend fun getCommands(appId: String): List<SlashCommand> {
        val commands = getCommandsIntern(appId)
        val appInfo = try {
            AppInfoManager.getAppInfo(appId)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.warn("Failed to get app info of $appId for its commands", e)
            null
        }

        return mergeCommands(commands, appInfo?.commands.orEmpty())
    }

    // requested: the commands of apps.about.info, which reflects the configuration the app is requesting
    // installed: the commands of apps.profile.get and the marketplace page, which reflect the version that is
    // currently installed. Those still contain commands the developer has removed in the meantime, so they may only
    // fill in missing descriptions. They are only used as the command list itself if apps.about.info gave us nothing
    // (it sometimes returns an empty list for apps which clearly have commands)
    internal fun mergeCommands(requested: List<SlashCommand>, installed: List<SlashCommand>): List<SlashCommand> {
        val all = requested + installed
        val names = (requested.ifEmpty { installed }).map { it.name }.distinctBy { CommandOwnership.normalize(it) }
        val byName = all.groupBy { CommandOwnership.normalize(it.name) }
        return names.map { name ->
            val duplicates = byName[CommandOwnership.normalize(name)].orEmpty()
            SlashCommand(
                name = name,
                description = duplicates.firstNotEmpty { it.description },
                usageHint = duplicates.firstNotEmpty { it.usageHint }
            )
        }
    }

    private suspend fun getCommandsIntern(appId: String): MutableList<SlashCommand> {
        requireValid()
        require(appId.isNotBlank()) { "appId cannot be blank" }
        require(appId.startsWith('A')) { "appId must start with A" }
        require(appId.all { it.isLetterOrDigit() }) { "appId must contain only letters and digits" }

        // we have two shoots at this

        // DEVELOPER NODE:
        // the problem is there is no (official) API for this,
        // so we use two unofficial APIs, which don't have documentations,
        // I experimented with those apis, and sometimes it returns the "slash_commands" list, but not always,
        // often I got an empty list on apps that clearly have slash commands
        // so I dont know how to handle this
        // TODO: figure this out

        var firstTry: JsonObject? = null

        // 1. the simple one
        try {
            var text = ""
            val json = SlackClientSession.call("apps.about.info") { token ->
                val response = SharedData.httpClient.get("https://slack.com/api/apps.about.info") {
                    sessionCookie()
                    parameter("token", token)
                    parameter("app_id", appId)
                }
                text = response.bodyAsText()
                SharedData.json.parseToJsonElement(text).jsonObject
            } ?: error("No client token for apps.about.info")
            if (json["ok"]?.jsonPrimitive?.booleanOrNull != null) {
                if ((json["error"] as? JsonPrimitive)?.contentOrNull != "app_not_found") {
                    firstTry = json
//                    logger.warn("Failed to fetch commands for app $appId: $text")
                }
            } else {
                val slashCommands = json["slash_commands"]?.jsonArray
                if (slashCommands == null) {
                    logger.error("Response did not contain slash_commands: $text")
                } else {
                    // the problem is if slash_commands is empty, that does not mean it have no commands
                    // yeah, I know kinda bad, but it is so
                    if (!slashCommands.isEmpty()) {
                        return slashCommands.mapNotNullTo(mutableListOf()) {
                            try {
                                val jsonObject = it.jsonObject
                                SlashCommand(
                                    name = jsonObject["name"]?.jsonPrimitive?.contentOrNull
                                        ?: throw IllegalArgumentException("name is missing in $jsonObject"),
                                    description = jsonObject["description"]?.jsonPrimitive?.contentOrNull ?: "",
                                    usageHint = jsonObject["usage_hint"]?.jsonPrimitive?.contentOrNull ?: ""
                                )
                            } catch (e: Exception) {
                                logger.error("Failed to parse slash command: $it", e)
                                null
                            }
                        }
                    }
                }
            }
        } catch (e: Exception) {
            logger.error("Failed to fetch commands for app $appId", e)
        }

        // ok, first shoot missed,
        // the second try (the marketplace page) is done by AppInfoManager, which streams the page instead of loading
        // the whole page into memory, getCommands falls back to those commands (see mergeCommands)

        logger.debug("apps.about.info returned no commands for app $appId: $firstTry")

        // if both of our attempts failed, return an empty list
        return mutableListOf()
    }

    suspend fun indexCommands(appId: String): List<SlashCommand> {
        val commands = getCommands(appId)

        try {
            DatabaseManager.transaction {
                AppCommandsTable.batchUpsert(
                    commands.distinctBy { CommandOwnership.normalize(it.name) },
                    onUpdateExclude = listOf(AppCommandsTable.active, AppCommandsTable.ownerSource, AppCommandsTable.updatedAt),
                    shouldReturnGeneratedValues = false
                ) {
                    this[AppCommandsTable.command] = CommandOwnership.normalize(it.name)
                    this[AppCommandsTable.app] = appId
                    this[AppCommandsTable.active] = false
                    this[AppCommandsTable.ownerSource] = CommandOwnerSource.INDEX.value
                }
            }
        } catch (e: Exception) {
            logger.error("Failed to index commands for app $appId", e)
        }
        return commands
    }

    private suspend fun activeRows(commands: Collection<String>): List<CommandOwnerRow> {
        val normalized = commands.map { CommandOwnership.normalize(it) }.distinct()
        if (normalized.isEmpty()) return emptyList()
        return DatabaseManager.transaction {
            AppCommandsTable.selectAll()
                .where { (AppCommandsTable.command inList normalized) and (AppCommandsTable.active eq true) }
                .map { it.toOwnerRow() }
                .toList()
        }
    }

    // every app we know of for the command: the owner, previous owners and apps which only requested it
    suspend fun registrations(command: String): CommandOwnership.Registrations {
        val normalized = CommandOwnership.normalize(command)
        val rows = DatabaseManager.transaction {
            AppCommandsTable.selectAll()
                .where { AppCommandsTable.command eq normalized }
                .map { it.toOwnerRow() }
                .toList()
        }
        return CommandOwnership.registrations(rows)
    }

    // the "app" of built-in Slack commands (e.g. /remind)
    fun isCore(app: String) = app == CORE

    suspend fun isCommandFree(command: String): Boolean = activeRows(listOf(command)).isEmpty()

    suspend fun commandOwnedBy(command: String): String? =
        CommandOwnership.owners(activeRows(listOf(command))).values.firstOrNull()

    suspend fun areCommandFree(commands: List<String>): Boolean = activeRows(commands).isEmpty()

    // command -> the app which currently owns it (exactly one per command)
    suspend fun returnCommandOwners(commands: List<String>): Map<String, String> =
        CommandOwnership.owners(activeRows(commands))

    // the commands of the app which are owned by another app (or slack itself)
    suspend fun findCommandConflicts(appId: String, commands: List<String>): Map<String, String> =
        CommandOwnership.conflicts(appId, commands, activeRows(commands))

    private inline fun <T> List<T>.firstNotEmpty(
        selector: (T) -> String
    ): String {
        return firstNotNullOfOrNull { item ->
            selector(item).takeIf { it.isNotBlank() }
        } ?: ""
    }
}