package com.fantamomo.slack.approver.manager

import com.fantamomo.slack.approver.data.Config
import com.fantamomo.slack.approver.data.SharedData
import io.ktor.client.request.*
import io.ktor.client.statement.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonObject
import org.slf4j.LoggerFactory
import kotlin.time.Duration.Companion.minutes

// Knows which scopes the bot token currently has.
//
// Some features need scopes the app did not need before (reactions, message events, customized messages, ...).
// New scopes are only granted after the app was reinstalled, so the program must work without them: every optional
// feature asks here first and silently does nothing if its scope is missing. The scopes are re-read regularly,
// so a reinstall is picked up without a restart.
object SlackScopes {
    private val logger = LoggerFactory.getLogger(SlackScopes::class.java)

    // the optional bot scopes and what they are used for (they are not reported as unnecessary)
    val OPTIONAL_BOT_SCOPES = mapOf(
        "channels:history" to "message events of public channels (review channel anchor, finding the request messages in the approvals channel)",
        "groups:history" to "message events of private channels (review channel anchor in a private review channel)",
        "pins:write" to "pinning the anchor message in the review channel",
        "reactions:write" to "reacting to the request messages in the approvals channel",
        "chat:write.customize" to "posting who resolved a request with their name and avatar",
        "users:read" to "names and avatars of users (only needed without a client token)",
    )

    private val REFRESH_INTERVAL = 30.minutes

    @Volatile
    private var botScopes: Set<String>? = null

    // scopes slack told us are missing (missing_scope), until the next refresh
    private val missing: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    // unknown (null) means we could not read them, optional features are then disabled
    fun botScopes(): Set<String>? = botScopes

    fun hasBotScope(scope: String): Boolean = botScopes?.contains(scope) == true && scope !in missing

    fun setBotScopes(scopes: Collection<String>) {
        val new = scopes.map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        val old = botScopes
        botScopes = new
        missing.clear()
        if (old != null && old != new) {
            logger.info("The bot scopes changed, added: ${(new - old).ifEmpty { listOf("none") }.joinToString()}, removed: ${(old - new).ifEmpty { listOf("none") }.joinToString()}")
        }
    }

    // slack returned missing_scope for a call, so the feature is disabled until the next refresh
    fun markMissing(scope: String?) {
        if (scope.isNullOrBlank()) return
        for (s in scope.split(',').map { it.trim() }.filter { it.isNotEmpty() }) {
            if (missing.add(s)) logger.info("The bot token is missing the scope $s, the features which need it are disabled until it is granted")
        }
    }

    suspend fun runRefreshLoop() {
        while (true) {
            delay(REFRESH_INTERVAL)
            try {
                refresh()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // the old scopes stay, so nothing breaks
                logger.info("Could not refresh the bot scopes: ${e.message}")
            }
        }
    }

    suspend fun refresh() {
        val response = SharedData.httpClient.get("https://slack.com/api/auth.test") {
            bearerAuth(Config.SLACK_BOT_TOKEN)
        }
        val ok = (SharedData.json.parseToJsonElement(response.bodyAsText()).jsonObject["ok"] as? JsonPrimitive)?.booleanOrNull == true
        @Suppress("UastIncorrectHttpHeaderInspection")
        val header = response.headers["x-oauth-scopes"]
        if (ok && header != null) setBotScopes(header.split(","))
    }
}
