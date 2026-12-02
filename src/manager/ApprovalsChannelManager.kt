package com.fantamomo.slack.approver.manager

import com.fantamomo.slack.approver.App
import com.fantamomo.slack.approver.data.RateLimits
import com.fantamomo.slack.approver.data.Settings
import com.fantamomo.slack.approver.db.ApprovalMessageTable
import com.fantamomo.slack.approver.model.InstallRequestRecord
import com.fantamomo.slack.approver.model.RequestDecision
import com.fantamomo.slack.approver.model.RequestDecisionReason
import com.fantamomo.slack.approver.model.RequestStatus
import com.fantamomo.slack.approver.utils.ExpiringCache
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.singleOrNull
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.neq
import org.jetbrains.exposed.v1.r2dbc.select
import org.jetbrains.exposed.v1.r2dbc.selectAll
import org.jetbrains.exposed.v1.r2dbc.upsert
import org.slf4j.LoggerFactory
import kotlin.math.abs
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes

// Makes the outcome of a request visible in the channel in which Slack posts the app requests (#slack-app-approvals),
// for people who can see that channel but not our log channel.
//
// How Slack handles that channel:
// - Slackbot posts one top level message per request (metadata event_type "slack_system.workspace_admin.app_request").
//   Every new request (also the same app requested again) gets a new message.
// - While the request is pending, the message has an attachment with the approve/restrict buttons and the callback id
//   "whitelist_<app id>_<request id>_<team id>" (update requests have "upgrade_request" on the scopes attachment).
// - When an admin approves, restricts or cancels the request, Slack edits the message: the buttons are replaced by an
//   attachment with the fallback "App request has been resolved." (":white_check_mark: <@admin> approved ...",
//   ":x: <@admin> cancelled ...", ":no_entry_sign: <@admin> denied ..."), always naming the account of this program.
//   Requests Slack automation resolves are posted with that attachment already.
// - Requests that are only denied by us (they stay pending in Slack, see README "Rejecting") and requests the requester
//   withdrew in Slack are NOT changed, they still look pending forever. Reminders are posted in the thread.
//
// So we add a reaction for withdrawn, cancelled and denied requests, and replace it when the outcome changes (an
// automatically denied request can still be approved, reviewed or withdrawn). The reaction we added is stored.
// In the thread we post who really approved/denied/restricted a request,
// because Slack only names our account.
object ApprovalsChannelManager {
    private val logger = LoggerFactory.getLogger(ApprovalsChannelManager::class.java)

    const val APP_REQUEST_EVENT_TYPE = "slack_system.workspace_admin.app_request"
    private const val RESOLVED_FALLBACK = "App request has been resolved."

    // reactions for the outcomes
    const val REACTION_WITHDRAWN = "outbox_tray"
    const val REACTION_CANCELLED = "x"
    const val REACTION_DENIED = "no_entry_sign"
    const val REACTION_UNDONE = "leftwards_arrow_with_hook"

    private const val LOOKUP_ATTEMPTS = 4

    private val mutex = Mutex()

    // requests whose message we are still looking for (slack may post it a bit after the app_requested event)
    private val retries = ExpiringCache<String, Int>(maxSize = 1_000, defaultTtl = 2.hours)

    // a problem with the channel (bot not in it, missing scope, ...) is logged once per hour, not for every request
    private val loggedProblems = ExpiringCache<String, Boolean>(maxSize = 50, defaultTtl = 1.hours)

    private data class StoredMessage(val channel: String, val ts: String, val reaction: String?)

    enum class Action(val emoji: String, val verb: String) {
        APPROVED("white_check_mark", "approved"),
        DENIED("x", "denied"),
        RESTRICTED("no_entry_sign", "restricted"),
    }

    fun channel(): String? = SettingsManager[Settings.APPROVALS_CHANNEL]?.trim()?.takeIf { it.isNotEmpty() }

    // public channels need channels:history, private ones groups:history (private channel ids also start with C
    // nowadays, so we can not know which one is needed, slack tells us with missing_scope)
    private fun canReadChannel(): Boolean =
        SlackScopes.hasBotScope("channels:history") || SlackScopes.hasBotScope("groups:history")

    // Slack normally posts the request message BEFORE we get app_requested (and before our review message exists).
    // With the message events of the approvals channel we remember the message as soon as it is posted, keyed by the
    // request id of its buttons, so the request finds it without searching the history. The request does not have
    // to exist yet. Resolved messages (slack automation) have no request id, those are still found by searching.
    suspend fun onMessageEvent(event: JsonObject) {
        val channel = channel() ?: return
        if (event.string("channel") != channel) return
        // only new messages, edits (slack resolving the request) are not needed
        if (event.string("subtype") != null && event.string("subtype") != "bot_message") return
        if (!isAppRequestMessage(event)) return
        val ts = event.string("ts") ?: return
        val requestId = requestIdOf(event) ?: return

        val isNew = mutex.withLock {
            if (loadStored(requestId) != null) return@withLock false
            save(requestId, channel, ts, null)
            true
        }
        if (isNew) {
            logger.debug("Slack posted the message of request {} in the approvals channel ({})", requestId, ts)
            // if we were faster than slack, the request already waits for its reaction
            if (InstallRequestRepository.exists(requestId)) onRequestChanged(requestId)
        }
    }

    // the request id from the callback id of the buttons ("whitelist_<app id>_<request id>_<team id>")
    internal fun requestIdOf(message: JsonObject): String? = message.attachments()
        .firstNotNullOfOrNull { attachment ->
            attachment.string("callback_id")?.split('_')?.firstOrNull { it.startsWith("Ar") }
        }

    suspend fun onRequestChanged(requestId: String) {
        if (!SettingsManager.bool(Settings.APPROVALS_REACTIONS)) return
        val channel = channel() ?: return
        if (!SlackScopes.hasBotScope("reactions:write")) return

        mutex.withLock {
            val record = InstallRequestRepository.getRequest(requestId) ?: return
            syncReaction(record, channel)
        }
    }

    // the reaction the message of the request should have. slackResolved: if Slack itself shows that the request is
    // resolved (only needed for requests resolved by a third party)
    internal fun desiredReaction(record: InstallRequestRecord, slackResolved: Boolean): String? {
        // slack shows what its automation did, there is nothing to add
        if (record.automaticDecisionReason == RequestDecisionReason.SLACK_AUTOMATION && record.resolvedBy == null) return null
        return when (record.status) {
            RequestStatus.PENDING_REVIEW, RequestStatus.APPROVED -> null
            RequestStatus.WITHDRAWN ->
                // resolved by someone outside of this program: if slack shows a resolution, an admin resolved it in
                // slack (visible already), otherwise the requester withdrew it
                if (record.resolvedBy == "THIRD_PARTY" && slackResolved) null else REACTION_WITHDRAWN

            RequestStatus.DENIED -> when (record.resolution) {
                RequestDecision.DENIED -> REACTION_CANCELLED
                RequestDecision.RESTRICTED -> REACTION_DENIED
                RequestDecision.UNDONE -> REACTION_UNDONE
                RequestDecision.WITHDRAWN -> REACTION_WITHDRAWN
                RequestDecision.APPROVED -> null
                // denied by our rules, slack still shows it as pending
                null -> REACTION_DENIED
            }
        }
    }

    private suspend fun syncReaction(record: InstallRequestRecord, channel: String) {
        val stored = loadStored(record.requestId)?.takeIf { it.channel == channel }
        // nothing to add and nothing to remove, so the message does not need to be looked up (saves API calls,
        // most requests are approved automatically)
        val isThirdParty = record.status == RequestStatus.WITHDRAWN && record.resolvedBy == "THIRD_PARTY"
        if (stored?.reaction == null && !isThirdParty && desiredReaction(record, slackResolved = false) == null) return
        var message: JsonObject? = null
        val ts = stored?.ts ?: run {
            message = findMessage(record, channel)
            message?.string("ts")
        }

        if (ts == null) {
            scheduleRetry(record)
            return
        }
        retries.remove(record.requestId)

        // only needed for requests resolved by a third party (the message is only loaded then)
        val slackResolved = if (isThirdParty) {
            val msg = message ?: runCatchingSuspend { fetchMessage(channel, ts) }
            msg != null && isResolvedBySlack(msg)
        } else false
        val desired = desiredReaction(record, slackResolved)
        val current = stored?.reaction
        if (stored != null && current == desired) return

        var applied: String? = current
        if (current != null) {
            val result = SlackManager.removeReaction(channel, ts, current)
            if (result.ok || result.error == "no_reaction") applied = null
            else logProblem("remove", "Could not remove the reaction :$current: from the request message of ${record.requestId}: ${result.error}")
        }
        if (desired != null && applied == null) {
            val result = SlackManager.addReaction(channel, ts, desired)
            if (result.ok || result.error == "already_reacted") applied = desired
            else logProblem(result.error ?: "add", "Could not add a reaction to the request messages in <#$channel>: ${result.error}${hint(result.error)}")
        }
        save(record.requestId, channel, ts, applied)
        if (applied != current) logger.info("Request ${record.requestId}: reaction in the approvals channel is now ${applied?.let { ":$it:" } ?: "none"}")
    }

    private fun scheduleRetry(record: InstallRequestRecord) {
        // only requests of the last hours can still get their message
        val ageSeconds = Clock.System.now().epochSeconds - record.requestedAt
        if (ageSeconds > 6.hours.inWholeSeconds) return
        val attempt = (retries[record.requestId] ?: 0) + 1
        if (attempt > LOOKUP_ATTEMPTS) {
            logger.info("Could not find the message of request ${record.requestId} in the approvals channel")
            return
        }
        retries[record.requestId] = attempt
        App.scope.launch {
            delay((2 * attempt).minutes)
            onRequestChanged(record.requestId)
        }
    }

    // posts who approved/denied/restricted the request in its thread in the approvals channel, as that person if the
    // bot may customize its messages (chat:write.customize), never pings anyone except when the name is unknown
    fun postActor(record: InstallRequestRecord, actorId: String, action: Action) {
        if (!SettingsManager.bool(Settings.APPROVALS_ACTOR_POSTS)) return
        val channel = channel() ?: return
        App.scope.launch {
            try {
                postActorInternal(record, channel, actorId, action)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.error("Failed to post the ${action.verb} message of ${record.requestId} in the approvals channel", e)
            }
        }
    }

    private suspend fun postActorInternal(record: InstallRequestRecord, channel: String, actorId: String, action: Action) {
        val ts = mutex.withLock {
            loadStored(record.requestId)?.takeIf { it.channel == channel }?.ts
                ?: findMessage(record, channel)?.string("ts")?.also { save(record.requestId, channel, it, null) }
        } ?: run {
            logger.info("Could not find the message of request ${record.requestId} in the approvals channel, not posting who ${action.verb} it")
            return
        }

        val customize = SlackScopes.hasBotScope("chat:write.customize")
        val profile = SlackUsers.profile(actorId)

        val result = SlackManager.botApi("chat.postMessage", RateLimits.CHAT_POST_MESSAGE) {
            addProperty("channel", channel)
            addProperty("thread_ts", ts)
            addProperty("unfurl_links", false)
            addProperty("unfurl_media", false)
            if (customize && profile != null) {
                addProperty("username", profile.name)
                profile.avatarUrl?.let { addProperty("icon_url", it) }
                addProperty("text", ":${action.emoji}: ${action.verb.replaceFirstChar { it.uppercase() }} this request.")
            } else {
                addProperty("text", ":${action.emoji}: This request was ${action.verb} by <@$actorId>.")
            }
        }
        if (!result.ok) {
            logProblem("post:${result.error}", "Could not post in the threads of the approvals channel <#$channel>: ${result.error}${hint(result.error)}")
        }
    }

    private suspend fun findMessage(record: InstallRequestRecord, channel: String): JsonObject? {
        if (!canReadChannel()) {
            logProblem("history-scope", "The bot needs channels:history (groups:history for a private channel) to find the request messages in the approvals channel")
            return null
        }
        // slack posts the message when the request is created
        val result = SlackManager.botApiGet(
            "conversations.history",
            mapOf(
                "channel" to channel,
                "oldest" to (record.requestedAt - 10 * 60).toString(),
                "latest" to (record.requestedAt + 60 * 60).toString(),
                "inclusive" to "true",
                "limit" to "100",
            ),
            RateLimits.CONVERSATIONS_HISTORY,
            low = true,
        )
        if (!result.ok) {
            logProblem("history:${result.error}", "Could not read the approvals channel <#$channel>: ${result.error}${hint(result.error)}")
            return null
        }
        val messages = (result.json?.get("messages") as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
        val claimed = claimedTs(channel, messages.mapNotNull { it.string("ts") }, record.requestId)
        return matchMessage(messages, record, claimed)
    }

    private suspend fun fetchMessage(channel: String, ts: String): JsonObject? {
        val result = SlackManager.botApiGet(
            "conversations.history",
            mapOf("channel" to channel, "latest" to ts, "oldest" to ts, "inclusive" to "true", "limit" to "1"),
            RateLimits.CONVERSATIONS_HISTORY,
            low = true,
        )
        return (result.json?.get("messages") as? JsonArray)?.firstOrNull() as? JsonObject
    }

    // finds the message slack posted for the request. Pure, so it can be tested
    internal fun matchMessage(messages: List<JsonObject>, record: InstallRequestRecord, claimed: Set<String>): JsonObject? {
        val requestMessages = messages.filter { isAppRequestMessage(it) }

        // pending requests name the request id in the callback id of the buttons
        requestMessages.firstOrNull { message ->
            message.attachments().any { it.string("callback_id")?.split('_')?.contains(record.requestId) == true }
        }?.let { return it }

        // otherwise: the message of the same user for the same app that is closest to the creation of the request
        val user = "<@${record.userId}>"
        val app = "/marketplace/${record.appId}"
        return requestMessages
            .filter { message ->
                val ts = message.string("ts") ?: return@filter false
                val text = message.string("text").orEmpty()
                ts !in claimed && text.contains(user) && text.contains(app)
            }
            .minByOrNull { abs((it.string("ts")?.toDoubleOrNull() ?: 0.0) - record.requestedAt) }
    }

    internal fun isAppRequestMessage(message: JsonObject): Boolean {
        if (message.string("thread_ts") != null && message.string("thread_ts") != message.string("ts")) return false
        val eventType = (message["metadata"] as? JsonObject)?.string("event_type")
        return eventType == APP_REQUEST_EVENT_TYPE || (eventType == null && message.string("user") == "USLACKBOT" &&
                message.string("text")?.contains("/marketplace/") == true)
    }

    internal fun isResolvedBySlack(message: JsonObject): Boolean =
        message.attachments().any { it.string("fallback") == RESOLVED_FALLBACK }

    private fun JsonObject.attachments(): List<JsonObject> = (this["attachments"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>()

    private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull

    private fun escape(text: String) = text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("*", "")

    private fun hint(error: String?): String = when (error) {
        "not_in_channel", "channel_not_found" -> " (invite the bot to the channel)"
        "missing_scope" -> " (the app needs to be reinstalled with the new scopes)"
        else -> ""
    }

    private fun logProblem(key: String, message: String) {
        if (loggedProblems[key] != null) return
        loggedProblems[key] = true
        // the program works without it, it is only an optional feature
        logger.info(message)
    }

    private suspend fun <T> runCatchingSuspend(block: suspend () -> T): T? = try {
        block()
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    private suspend fun loadStored(requestId: String): StoredMessage? = DatabaseManager.transaction {
        ApprovalMessageTable.selectAll()
            .where { ApprovalMessageTable.requestId eq requestId }
            .map { StoredMessage(it[ApprovalMessageTable.channelId], it[ApprovalMessageTable.messageTs], it[ApprovalMessageTable.reaction]) }
            .singleOrNull()
    }

    // message ts which already belong to another request
    private suspend fun claimedTs(channel: String, ts: List<String>, requestId: String): Set<String> {
        if (ts.isEmpty()) return emptySet()
        return DatabaseManager.transaction {
            ApprovalMessageTable.select(ApprovalMessageTable.messageTs)
                .where {
                    (ApprovalMessageTable.channelId eq channel) and (ApprovalMessageTable.messageTs inList ts) and
                            (ApprovalMessageTable.requestId neq requestId)
                }
                .map { it[ApprovalMessageTable.messageTs] }
                .toList()
                .toSet()
        }
    }

    private suspend fun save(requestId: String, channel: String, ts: String, reaction: String?) {
        DatabaseManager.transaction {
            ApprovalMessageTable.upsert {
                it[ApprovalMessageTable.requestId] = requestId
                it[channelId] = channel
                it[messageTs] = ts
                it[this.reaction] = reaction
                it[updatedAt] = Clock.System.now()
            }
        }
    }
}
