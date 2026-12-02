package com.fantamomo.slack.approver.manager

import com.fantamomo.slack.approver.data.Config
import com.fantamomo.slack.approver.data.RateLimits
import com.fantamomo.slack.approver.data.Settings
import com.fantamomo.slack.approver.data.SharedData
import com.fantamomo.slack.approver.db.ReviewThreadTable
import com.fantamomo.slack.approver.model.InstallRequestRecord
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import org.jetbrains.exposed.v1.core.*
import org.jetbrains.exposed.v1.r2dbc.insertIgnore
import org.jetbrains.exposed.v1.r2dbc.selectAll
import org.jetbrains.exposed.v1.r2dbc.update
import org.slf4j.LoggerFactory
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

// Keeps one "anchor" message at the bottom of the review channel, which links all open requests and all open threads
// people started in the channel, so they don't get buried under the bot messages (inspired by the anchor of
// https://github.com/transcental/slack-extra, which reposts a fixed message).
//
// - Every new top level message in the review channel (by a person or a bot, also thread replies sent to the channel)
//   deletes the anchor and posts it again at the bottom. Several messages in a short time only repost it once.
// - Changes of the requests only update the anchor in place.
// - A top level message of a person starts a tracked thread. It stays in the anchor until it is marked as done (button
//   in the anchor or `/app-approver threads done <link>`) or until nobody replied for AUTO_FINISH_AFTER.
// - The anchor never pings: no user/channel mentions, links are permalinks and excerpts are stripped of mentions.
// - With the bot scope pins:write the anchor is pinned, so it is highlighted. The pin goes away with the deleted old
//   anchor, so there is only ever one pinned anchor.
//
// The message events need the bot scopes channels:history/groups:history and the message.channels/message.groups
// event subscriptions. Without them the anchor still works, but is only moved down by our own messages.
object ReviewAnchorManager {
    private val logger = LoggerFactory.getLogger(ReviewAnchorManager::class.java)

    // the fallback text of the anchor (notifications, not shown in the channel), also used to recognize our own anchor
    // in the message events
    const val ANCHOR_TEXT = "Open requests and threads in this channel"
    const val ANCHOR_EVENT_TYPE = "app_approver_anchor"
    const val ACTION_THREAD_DONE = "review_thread_done"

    val AUTO_FINISH_AFTER: Duration = 14.days

    private val DEBOUNCE = 3.seconds
    private val HOUSEKEEPING_INTERVAL = 1.hours
    private const val MAX_REQUESTS_SHOWN = 30
    private const val MAX_THREADS_SHOWN = 15
    private const val EXCERPT_LENGTH = 90

    // subtypes of messages which are new messages in the channel, everything else (edits, joins, ...) is ignored
    private val NEW_MESSAGE_SUBTYPES = setOf(null, "bot_message", "file_share", "me_message", "thread_broadcast")

    // subtypes of top level messages which start a tracked thread (if a person wrote them)
    private val HUMAN_SUBTYPES = setOf(null, "file_share", "me_message")

    private enum class Work { UPDATE, REPOST }

    private val signals = Channel<Unit>(Channel.CONFLATED)

    @Volatile
    private var pending: Work? = null

    private val mutex = Mutex()

    data class TrackedThread(
        val channel: String,
        val ts: String,
        val userId: String?,
        val excerpt: String,
        val createdAt: Instant,
        val lastActivityAt: Instant,
    )

    fun isEnabled(): Boolean = SettingsManager.bool(Settings.REVIEW_ANCHOR)

    private fun channel(): String = Config.SLACK_CHANNEL_REVIEW

    private fun anchorTs(): String? = SettingsManager[Settings.REVIEW_ANCHOR_TS]?.takeIf { it.isNotBlank() }

    // the open requests or threads changed, the anchor is updated where it is
    fun requestsChanged() = schedule(Work.UPDATE)

    // a new message was posted at the bottom of the channel, the anchor must be posted again below it
    fun channelMessagePosted() = schedule(Work.REPOST)

    private fun schedule(work: Work) {
        if (!isEnabled()) return
        // a repost includes an update
        if (pending != Work.REPOST) pending = work
        signals.trySend(Unit)
    }

    suspend fun run() = coroutineScope {
        // the startup is busy enough
        delay(1.minutes)
        launch {
            while (true) {
                try {
                    housekeeping()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    logger.error("Failed to finish inactive review threads", e)
                }
                delay(HOUSEKEEPING_INTERVAL)
            }
        }
        // after a restart we missed the messages of the downtime, so the anchor is posted again
        channelMessagePosted()
        while (isActive) {
            signals.receive()
            // several messages in a short time only move the anchor once
            delay(DEBOUNCE)
            val work = pending ?: continue
            pending = null
            try {
                mutex.withLock {
                    if (!isEnabled()) return@withLock
                    when (work) {
                        Work.REPOST -> repost()
                        Work.UPDATE -> update()
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.error("Failed to ${work.name.lowercase()} the anchor message in the review channel", e)
            }
        }
    }

    // ---- message events ----

    // a message event (message.channels / message.groups) of any channel the bot is in
    suspend fun onMessageEvent(event: kotlinx.serialization.json.JsonObject) {
        if (!isEnabled()) return
        val channel = event.string("channel") ?: return
        if (channel != channel()) return

        val subtype = event.string("subtype")
        if (subtype == "message_deleted") {
            onMessageDeleted(channel, event.string("deleted_ts") ?: return)
            return
        }
        if (subtype !in NEW_MESSAGE_SUBTYPES) return

        val ts = event.string("ts") ?: return
        if (isOwnAnchor(event, ts)) return

        val threadTs = event.string("thread_ts")
        if (threadTs != null && threadTs != ts) {
            // a reply: the thread is still active
            if (threadTs != anchorTs()) touchThread(channel, threadTs)
            // replies are not visible at the bottom of the channel, except when they are also sent to the channel
            if (subtype == "thread_broadcast") channelMessagePosted()
            return
        }

        val user = event.string("user")
        val isPerson = user != null && user != "USLACKBOT" && event.string("bot_id") == null && subtype in HUMAN_SUBTYPES
        if (isPerson) trackThread(channel, ts, user, event.string("text").orEmpty())
        channelMessagePosted()
    }

    private fun isOwnAnchor(event: kotlinx.serialization.json.JsonObject, ts: String): Boolean {
        if (ts == anchorTs()) return true
        val eventType = (event["metadata"] as? kotlinx.serialization.json.JsonObject)?.string("event_type")
        if (eventType == ANCHOR_EVENT_TYPE) return true
        // the event can arrive before we know the ts of the new anchor
        val fromUs = event.string("bot_id") == SharedData.botId || event.string("user") == SharedData.botUserId
        return fromUs && event.string("text") == ANCHOR_TEXT
    }

    private suspend fun onMessageDeleted(channel: String, deletedTs: String) {
        if (deletedTs == anchorTs()) {
            // someone deleted the anchor (or it was us), it is posted again
            SettingsManager.remove(Settings.REVIEW_ANCHOR_TS.name)
            channelMessagePosted()
            return
        }
        // a deleted thread start can not be finished by anyone anymore
        if (finishThread(channel, deletedTs, "DELETED")) requestsChanged()
    }

    // ---- threads ----

    private suspend fun trackThread(channel: String, ts: String, userId: String, text: String) {
        val now = Clock.System.now()
        DatabaseManager.transaction {
            ReviewThreadTable.insertIgnore {
                it[channelId] = channel
                it[threadTs] = ts
                it[this.userId] = userId
                it[excerpt] = sanitizeExcerpt(text).ifBlank { "(message without text)" }.take(200)
                it[createdAt] = now
                it[lastActivityAt] = now
            }
        }
    }

    private suspend fun touchThread(channel: String, threadTs: String) {
        DatabaseManager.transaction {
            ReviewThreadTable.update({
                (ReviewThreadTable.channelId eq channel) and (ReviewThreadTable.threadTs eq threadTs) and
                        ReviewThreadTable.finishedAt.isNull()
            }) {
                it[lastActivityAt] = Clock.System.now()
            }
        }
    }

    // returns false if the thread is not tracked or already finished
    suspend fun finishThread(channel: String, threadTs: String, finishedBy: String): Boolean {
        val updated = DatabaseManager.transaction {
            ReviewThreadTable.update({
                (ReviewThreadTable.channelId eq channel) and (ReviewThreadTable.threadTs eq threadTs) and
                        ReviewThreadTable.finishedAt.isNull()
            }) {
                it[finishedAt] = Clock.System.now()
                it[this.finishedBy] = finishedBy.take(20)
            }
        }
        if (updated > 0) {
            logger.info("Review thread $threadTs was marked as done by $finishedBy")
            requestsChanged()
        }
        return updated > 0
    }

    // opens a finished thread again, or starts tracking a thread that was not tracked (e.g. started before the
    // anchor was enabled). Returns false if the thread is already open
    suspend fun reopenThread(channel: String, threadTs: String, userId: String?): Boolean {
        val now = Clock.System.now()
        val changed = DatabaseManager.transaction {
            val reopened = ReviewThreadTable.update({
                (ReviewThreadTable.channelId eq channel) and (ReviewThreadTable.threadTs eq threadTs) and
                        ReviewThreadTable.finishedAt.isNotNull()
            }) {
                it[finishedAt] = null
                it[finishedBy] = null
                it[lastActivityAt] = now
            }
            if (reopened > 0) return@transaction true
            ReviewThreadTable.insertIgnore {
                it[channelId] = channel
                it[this.threadTs] = threadTs
                it[this.userId] = userId
                it[excerpt] = "Thread"
                it[createdAt] = now
                it[lastActivityAt] = now
            }.insertedCount > 0
        }
        if (changed) requestsChanged()
        return changed
    }

    suspend fun openThreads(channel: String = channel()): List<TrackedThread> = DatabaseManager.transaction {
        ReviewThreadTable.selectAll()
            .where { (ReviewThreadTable.channelId eq channel) and ReviewThreadTable.finishedAt.isNull() }
            .orderBy(ReviewThreadTable.createdAt, SortOrder.ASC)
            .map {
                TrackedThread(
                    channel = it[ReviewThreadTable.channelId],
                    ts = it[ReviewThreadTable.threadTs],
                    userId = it[ReviewThreadTable.userId],
                    excerpt = it[ReviewThreadTable.excerpt],
                    createdAt = it[ReviewThreadTable.createdAt],
                    lastActivityAt = it[ReviewThreadTable.lastActivityAt],
                )
            }
            .toList()
    }

    // finishes all threads without a reply for AUTO_FINISH_AFTER
    private suspend fun housekeeping() {
        val limit = Clock.System.now() - AUTO_FINISH_AFTER
        val finished = DatabaseManager.transaction {
            ReviewThreadTable.update({
                ReviewThreadTable.finishedAt.isNull() and (ReviewThreadTable.lastActivityAt less limit)
            }) {
                it[finishedAt] = Clock.System.now()
                it[finishedBy] = "AUTO"
            }
        }
        if (finished > 0) {
            logger.info("Finished $finished review threads without a reply for $AUTO_FINISH_AFTER")
            requestsChanged()
        }
    }

    // ---- the anchor ----

    // called when the setting is turned off, the anchor is removed
    suspend fun disable() {
        mutex.withLock {
            val ts = anchorTs() ?: return
            SlackManager.deleteMessage(channel(), ts)
            SettingsManager.remove(Settings.REVIEW_ANCHOR_TS.name)
        }
    }

    private suspend fun repost() {
        val channel = channel()
        val blocks = buildBlocks(channel)
        val result = SlackManager.botApi("chat.postMessage", RateLimits.CHAT_POST_MESSAGE) {
            addProperty("channel", channel)
            addProperty("text", ANCHOR_TEXT)
            addProperty("unfurl_links", false)
            addProperty("unfurl_media", false)
            add("blocks", blocks)
            add("metadata", JsonObject().apply {
                addProperty("event_type", ANCHOR_EVENT_TYPE)
                add("event_payload", JsonObject())
            })
        }
        val newTs = result.json?.get("ts")?.let { (it as? JsonPrimitive)?.contentOrNull }
        if (newTs == null) {
            logger.warn("Could not post the anchor message in the review channel: ${result.error}")
            return
        }
        val old = anchorTs()
        SettingsManager[Settings.REVIEW_ANCHOR_TS] = newTs
        pin(channel, newTs)
        // the old one is deleted after the new one exists, so there is always an anchor
        if (old != null && old != newTs) {
            val deleted = SlackManager.deleteMessage(channel, old)
            if (!deleted.ok && deleted.error != "message_not_found") {
                logger.info("Could not delete the old anchor message $old: ${deleted.error}")
            }
        }
    }

    // highlights the anchor, the pin of the old anchor is removed by slack when it is deleted
    private suspend fun pin(channel: String, ts: String) {
        if (!SlackScopes.hasBotScope("pins:write")) return
        val result = SlackManager.botApi("pins.add", RateLimits.PINS, low = true) {
            addProperty("channel", channel)
            addProperty("timestamp", ts)
        }
        if (!result.ok && result.error != "already_pinned") {
            logger.info("Could not pin the anchor message $ts: ${result.error}")
        }
    }

    private suspend fun update() {
        val ts = anchorTs() ?: return repost()
        val channel = channel()
        val blocks = buildBlocks(channel)
        val result = SlackManager.botApi("chat.update", RateLimits.CHAT_UPDATE, low = true) {
            addProperty("channel", channel)
            addProperty("ts", ts)
            addProperty("text", ANCHOR_TEXT)
            add("blocks", blocks)
        }
        if (!result.ok) {
            // deleted by someone or the review channel changed
            logger.info("Could not update the anchor message ($ts): ${result.error}, posting a new one")
            repost()
        }
    }

    private suspend fun buildBlocks(channel: String): JsonArray {
        val requests = InstallRequestRepository.getPendingRequests(limit = 100)
            .filter { (it.reviewChannelId ?: Config.SLACK_CHANNEL_REVIEW) == channel && it.reviewMessageTs != null }
            .sortedBy { it.requestedAt }
        val threads = openThreads(channel)
        return buildAnchorBlocks(channel, requests, threads, Clock.System.now())
    }

    // pure, so it can be tested
    internal fun buildAnchorBlocks(
        channel: String,
        requests: List<InstallRequestRecord>,
        threads: List<TrackedThread>,
        now: Instant,
    ): JsonArray {
        val blocks = JsonArray()
        fun section(text: String, accessory: JsonObject? = null) = blocks.add(JsonObject().apply {
            addProperty("type", "section")
            add("text", mrkdwn(text))
            if (accessory != null) add("accessory", accessory)
        })
        fun context(text: String) = blocks.add(JsonObject().apply {
            addProperty("type", "context")
            add("elements", JsonArray().apply { add(mrkdwn(text)) })
        })

        // nothing to do: one small line
        if (requests.isEmpty() && threads.isEmpty()) {
            context(":white_check_mark: No open requests or threads")
            return blocks
        }

        if (requests.isNotEmpty()) {
            val lines = requests.take(MAX_REQUESTS_SHOWN).map { request ->
                val link = SlackManager.permalink(channel, request.reviewMessageTs!!)
                val age = formatAge(now - Instant.fromEpochSeconds(request.requestedAt))
                "• <$link|${escapeLinkText(request.appName)}>  `$age`"
            }
            val more = requests.size - MAX_REQUESTS_SHOWN
            val all = if (more > 0) lines + "_…and $more more in the App Home_" else lines
            chunk(listOf(":inbox_tray: *Open requests* (${requests.size})") + all).forEach { section(it) }
        }

        if (threads.isNotEmpty()) {
            if (requests.isNotEmpty()) blocks.add(JsonObject().apply { addProperty("type", "divider") })
            context(":speech_balloon: *Open threads* (${threads.size})")
            for ((channel1, ts, _, excerpt, createdAt, lastActivityAt) in threads.take(MAX_THREADS_SHOWN)) {
                val link = SlackManager.permalink(channel1, ts)
                val started = formatAge(now - createdAt)
                val autoDone = formatAge((lastActivityAt + AUTO_FINISH_AFTER - now).coerceAtLeast(Duration.ZERO))
                section(
                    "<$link|${escapeLinkText(excerpt)}>\n_${started} ago · auto-done in ${autoDone}_",
                    JsonObject().apply {
                        addProperty("type", "button")
                        addProperty("action_id", ACTION_THREAD_DONE)
                        addProperty("value", ts)
                        add("text", JsonObject().apply {
                            addProperty("type", "plain_text")
                            addProperty("text", "Done")
                            addProperty("emoji", true)
                        })
                    }
                )
            }
            if (threads.size > MAX_THREADS_SHOWN) {
                context("…and ${threads.size - MAX_THREADS_SHOWN} more (`${Config.SLACK_SLASH_COMMAND} threads`)")
            }
        }
        return blocks
    }

    private fun mrkdwn(text: String) = JsonObject().apply {
        addProperty("type", "mrkdwn")
        addProperty("text", text)
    }

    private fun chunk(lines: List<String>, max: Int = 2900): List<String> {
        val result = mutableListOf<String>()
        val current = StringBuilder()
        for (line in lines) {
            if (current.isNotEmpty() && current.length + line.length + 1 > max) {
                result += current.toString()
                current.clear()
            }
            if (current.isNotEmpty()) current.append('\n')
            current.append(line)
        }
        if (current.isNotEmpty()) result += current.toString()
        return result
    }

    internal fun formatAge(duration: Duration): String = when {
        duration < 1.hours -> "${duration.inWholeMinutes.coerceAtLeast(1)}m"
        duration < 2.days -> "${duration.inWholeHours}h"
        else -> "${duration.inWholeDays}d"
    }

    private val USER_MENTION = Regex("<@[A-Z0-9]+(?:\\|[^>]*)?>")
    private val SPECIAL_MENTION = Regex("<!(?:[^>|]+)(?:\\|([^>]*))?>")
    private val CHANNEL_MENTION = Regex("<#[A-Z0-9]+(?:\\|([^>]*))?>")
    private val LINK = Regex("<([^>|]+)(?:\\|([^>]*))?>")
    private val WHITESPACE = Regex("\\s+")

    // the beginning of a message without anything that could ping someone (mentions, @here, user groups, ...)
    internal fun sanitizeExcerpt(text: String): String {
        val cleaned = text
            .replace(USER_MENTION, "@someone")
            .replace(SPECIAL_MENTION) { match -> match.groupValues[1].ifBlank { "@mention" }.removePrefix("@").let { "@$it" } }
            .replace(CHANNEL_MENTION) { match -> "#" + match.groupValues[1].ifBlank { "channel" } }
            .replace(LINK) { match -> match.groupValues[2].ifBlank { match.groupValues[1] } }
            .replace("&lt;", "‹").replace("&gt;", "›").replace("&amp;", "&")
            .replace("<", "‹").replace(">", "›")
            // a plain @here/@channel/@everyone in text never pings, but it is not nice to see it either
            .replace(WHITESPACE, " ")
            .trim()
        return if (cleaned.length > EXCERPT_LENGTH) cleaned.take(EXCERPT_LENGTH - 1).trimEnd() + "…" else cleaned
    }

    // link texts can not contain '>' or '|', and '&', '<', '>' must be escaped in mrkdwn
    private fun escapeLinkText(text: String) = text
        .replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("|", "¦")
        .ifBlank { "(unnamed)" }

    private fun kotlinx.serialization.json.JsonObject.string(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull
}
