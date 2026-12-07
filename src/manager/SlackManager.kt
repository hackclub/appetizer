package com.fantamomo.slack.approver.manager

import com.fantamomo.slack.approver.data.Config
import com.fantamomo.slack.approver.data.RateLimits
import com.fantamomo.slack.approver.data.SharedData
import com.fantamomo.slack.approver.model.ScopeIdentity
import com.fantamomo.slack.approver.slack.SlackInteractionHandler
import com.fantamomo.slack.approver.utils.ExpiringCache
import com.fantamomo.slack.approver.utils.Metrics
import com.fantamomo.slack.approver.utils.RateLimitAvoider
import com.slack.api.model.block.LayoutBlock
import com.slack.api.model.kotlin_extension.block.dsl.LayoutBlockDsl
import com.slack.api.model.kotlin_extension.block.withBlocks
import io.ktor.client.plugins.websocket.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.websocket.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.slf4j.LoggerFactory
import kotlin.contracts.ExperimentalContracts
import kotlin.contracts.InvocationKind
import kotlin.contracts.contract
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes

// manger for managing slack things
object SlackManager {

    private val logger = LoggerFactory.getLogger(SlackManager::class.java)

    private const val SLACK_API = "https://slack.com/api"
    private const val RECONNECT_DELAY_MS = 3000L
    private const val MAX_RECONNECT_DELAY_MS = 30000L // 30 seconds

    // slack allows at most 100 blocks in modals and home tabs
    const val MAX_VIEW_BLOCKS = 100

    // the dm channel ids, the cache is bounded, so it does not grow with every user that ever got a dm
    private val cachedDmId = ExpiringCache<String, String>(maxSize = 2_000, defaultTtl = 10.minutes)

    @Suppress("LEAKED_IN_PLACE_LAMBDA", "WRONG_INVOCATION_KIND") // yeah, scary but completely fine, just look into the withBlocks methode
    @OptIn(ExperimentalContracts::class)
    suspend fun sendMessage(
        channel: String,
        threadTs: String? = null,
        unfurl: Boolean? = false,
        builder: LayoutBlockDsl.() -> Unit
    ): String? {
        contract { callsInPlace(builder, InvocationKind.EXACTLY_ONCE) }
        val blocks = withBlocks(builder)
        return sendMessage(channel, threadTs, unfurl, blocks)
    }

    suspend fun sendMessage(
        channel: String,
        threadTs: String? = null,
        unfurl: Boolean? = false,
        blocks: List<LayoutBlock>
    ): String? {
        return try {
            val body = com.google.gson.JsonObject().apply {
                addProperty("channel", channel)
                if (threadTs != null) {
                    addProperty("thread_ts", threadTs)
                }
                if (unfurl != null) {
                    addProperty("unfurl_links", unfurl)
                    addProperty("unfurl_media", unfurl)
                }
                add("blocks", SharedData.gson.toJsonTree(blocks))
            }

            val response = RateLimits.CHAT_POST_MESSAGE.withLimit {
                SharedData.httpClient.post("$SLACK_API/chat.postMessage") {
                    bearerAuth(Config.SLACK_BOT_TOKEN)
                    contentType(ContentType.Application.Json)
                    setBody(SharedData.gson.toJson(body))
                }
            }

            val text = response.bodyAsText()
            val json = SharedData.json.parseToJsonElement(text).jsonObject

            if (json["ok"]?.jsonPrimitive?.booleanOrNull == true) {
                json["ts"]?.jsonPrimitive?.contentOrNull
            } else {
                logger.error("Failed to post message to channel $channel: $text")
                null
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.error("Error sending message to channel $channel", e)
            null
        }
    }

    // the result of a Slack Web API call: json is set if slack answered ok, otherwise error is set
    class ApiResult(val json: JsonObject?, val error: String?) {
        val ok: Boolean get() = json != null && error == null
    }

    // calls a method of the Slack Web API with the bot token and a JSON body (used for methods which change something).
    // Failures are NOT logged here (except at debug level), because for optional features a failure is expected
    // (missing scope, not in channel, ...), the caller decides how important it is
    suspend fun botApi(
        method: String,
        rateLimit: RateLimitAvoider? = null,
        low: Boolean = false,
        body: com.google.gson.JsonObject.() -> Unit
    ): ApiResult {
        val json = com.google.gson.JsonObject().apply(body)
        return callApi(method) {
            val call: suspend () -> HttpResponse = {
                SharedData.httpClient.post("$SLACK_API/$method") {
                    bearerAuth(Config.SLACK_BOT_TOKEN)
                    contentType(ContentType.Application.Json)
                    setBody(SharedData.gson.toJson(json))
                }
            }
            rateLimit?.withLimit(low = low) { call() } ?: call()
        }
    }

    // like botApi, but as a GET with query parameters
    suspend fun botApiGet(
        method: String,
        params: Map<String, String>,
        rateLimit: RateLimitAvoider? = null,
        low: Boolean = false,
    ): ApiResult = callApi(method) {
        val call: suspend () -> HttpResponse = {
            SharedData.httpClient.get("$SLACK_API/$method") {
                bearerAuth(Config.SLACK_BOT_TOKEN)
                for ((key, value) in params) parameter(key, value)
            }
        }
        rateLimit?.withLimit(low = low) { call() } ?: call()
    }

    private suspend fun callApi(method: String, call: suspend () -> HttpResponse): ApiResult {
        return try {
            val text = call().bodyAsText()
            val json = SharedData.json.parseToJsonElement(text).jsonObject
            if (json["ok"]?.jsonPrimitive?.booleanOrNull == true) {
                ApiResult(json, null)
            } else {
                val error = json["error"]?.jsonPrimitive?.contentOrNull ?: "unknown_error"
                Metrics.slackApiErrors.increment()
                if (error == "missing_scope") SlackScopes.markMissing(json["needed"]?.jsonPrimitive?.contentOrNull)
                logger.debug("{} failed: {}", method, text)
                ApiResult(null, error)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.debug("Error calling $method", e)
            ApiResult(null, "exception: ${e::class.simpleName}: ${e.message}")
        }
    }

    // a link to a message, it never pings anyone (the org url works for every workspace of the org)
    fun permalink(channel: String, ts: String, threadTs: String? = null): String {
        val base = SharedData.slackOrgUrl.toString().trimEnd('/')
        val link = "$base/archives/$channel/p${ts.replace(".", "")}"
        return if (threadTs != null && threadTs != ts) "$link?thread_ts=$threadTs&cid=$channel" else link
    }

    suspend fun deleteMessage(channel: String, ts: String): ApiResult =
        botApi("chat.delete", RateLimits.CHAT_DELETE) {
            addProperty("channel", channel)
            addProperty("ts", ts)
        }

    suspend fun addReaction(channel: String, ts: String, name: String): ApiResult =
        botApi("reactions.add", RateLimits.REACTIONS) {
            addProperty("channel", channel)
            addProperty("timestamp", ts)
            addProperty("name", name)
        }

    suspend fun removeReaction(channel: String, ts: String, name: String): ApiResult =
        botApi("reactions.remove", RateLimits.REACTIONS) {
            addProperty("channel", channel)
            addProperty("timestamp", ts)
            addProperty("name", name)
        }

    suspend fun sendTextMessage(
        channel: String,
        text: String,
        unfurl: Boolean? = false,
        threadTs: String? = null
    ): String? {
        return try {
            val body = com.google.gson.JsonObject().apply {
                addProperty("channel", channel)
                addProperty("text", text)
                if (threadTs != null) {
                    addProperty("thread_ts", threadTs)
                }
                if (unfurl != null) {
                    addProperty("unfurl_links", unfurl)
                    addProperty("unfurl_media", unfurl)
                }
            }

            val response = RateLimits.CHAT_POST_MESSAGE.withLimit {
                SharedData.httpClient.post("$SLACK_API/chat.postMessage") {
                    bearerAuth(Config.SLACK_BOT_TOKEN)
                    contentType(ContentType.Application.Json)
                    setBody(SharedData.gson.toJson(body))
                }
            }

            val responseText = response.bodyAsText()
            val json = SharedData.json
                .parseToJsonElement(responseText)
                .jsonObject

            if (json["ok"]?.jsonPrimitive?.booleanOrNull == true) {
                json["ts"]?.jsonPrimitive?.contentOrNull
            } else {
                logger.error("Failed to post text message to channel ${channel}: $responseText")
                null
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.error("Error sending text message to channel $channel", e)
            null
        }
    }

    suspend fun sendEphemeral(
        responseUrl: Url,
        builder: LayoutBlockDsl.() -> Unit
    ) {
        require(responseUrl.host == "hooks.slack.com") { "Invalid response URL: $responseUrl" }
        try {
            val blocks = withBlocks(builder)

            val body = com.google.gson.JsonObject().apply {
                add("blocks", SharedData.gson.toJsonTree(blocks))
            }

            logger.debug("Sending ephemeral message to {}: {}", responseUrl, body)

            val response = RateLimits.CHAT_POST_EPHEMERAL.withLimit {
                SharedData.httpClient.post(responseUrl) {
                    bearerAuth(Config.SLACK_BOT_TOKEN)
                    contentType(ContentType.Application.Json)
                    setBody(SharedData.gson.toJson(body))
                }
            }

            val text = response.bodyAsText()

            if (text != "ok") {
                logger.error("Failed to post ephemeral message within interaction ($responseUrl): $text")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.error("Error sending ephemeral message within interaction ($responseUrl)", e)
        }
    }

    suspend fun sendEphemeral(
        channel: String,
        userId: String,
        threadTs: String? = null,
        builder: LayoutBlockDsl.() -> Unit
    ) {
        try {
            val blocks = withBlocks(builder)

            val body = com.google.gson.JsonObject().apply {
                addProperty("channel", channel)
                if (threadTs != null) {
                    addProperty("thread_ts", threadTs)
                }
                addProperty("user", userId)
                add("blocks", SharedData.gson.toJsonTree(blocks))
            }

            val response = RateLimits.CHAT_POST_EPHEMERAL.withLimit {
                SharedData.httpClient.post("$SLACK_API/chat.postEphemeral") {
                    bearerAuth(Config.SLACK_BOT_TOKEN)
                    contentType(ContentType.Application.Json)
                    setBody(SharedData.gson.toJson(body))
                }
            }

            val text = response.bodyAsText()
            val json = SharedData.json.parseToJsonElement(text).jsonObject

            if (json["ok"]?.jsonPrimitive?.booleanOrNull == true) {
                json["ts"]?.jsonPrimitive?.contentOrNull
            } else {
                logger.error("Failed to post ephemeral message to channel $channel: $text")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.error("Error sending ephemeral message to channel $channel", e)
        }
    }

    suspend fun updateMessage(
        channel: String,
        ts: String,
        builder: LayoutBlockDsl.() -> Unit
    ): Boolean {
        return try {
            val blocks = withBlocks(builder)

            val body = com.google.gson.JsonObject().apply {
                addProperty("channel", channel)
                addProperty("ts", ts)
                add("blocks", SharedData.gson.toJsonTree(blocks))
            }

            val response = RateLimits.CHAT_UPDATE.withLimit {
                SharedData.httpClient.post("$SLACK_API/chat.update") {
                    bearerAuth(Config.SLACK_BOT_TOKEN)
                    contentType(ContentType.Application.Json)
                    setBody(SharedData.gson.toJson(body))
                }
            }

            val text = response.bodyAsText()
            val json = SharedData.json.parseToJsonElement(text).jsonObject
            val ok = json["ok"]?.jsonPrimitive?.booleanOrNull == true

            if (!ok) {
                logger.error("Failed to update message $ts in channel $channel: $text")
            }

            ok
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.error("Error updating message $ts in channel $channel", e)
            false
        }
    }

    suspend fun openDm(userId: String): String? {
        cachedDmId[userId]?.let { return it }

        return try {
            val body = com.google.gson.JsonObject().apply {
                addProperty("users", userId)
            }

            val response = RateLimits.CONVERSATION_OPEN.withLimit {
                SharedData.httpClient.post("$SLACK_API/conversations.open") {
                    bearerAuth(Config.SLACK_BOT_TOKEN)
                    contentType(ContentType.Application.Json)
                    setBody(SharedData.gson.toJson(body))
                }
            }

            val text = response.bodyAsText()
            val json = SharedData.json.parseToJsonElement(text).jsonObject

            if (json["ok"]?.jsonPrimitive?.booleanOrNull == true) {
                val dmChannelId = json["channel"]
                    ?.jsonObject
                    ?.get("id")
                    ?.jsonPrimitive
                    ?.contentOrNull
                if (dmChannelId != null) {
                    cachedDmId[userId] = dmChannelId
                }
                dmChannelId
            } else {
                logger.error("Failed to open DM with user $userId: $text")
                null
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.error("Error opening DM with user $userId", e)
            null
        }
    }

    suspend fun sendDm(
        userId: String,
        unfurl: Boolean? = false,
        builder: LayoutBlockDsl.() -> Unit
    ): String? {
        val channelId = openDm(userId) ?: return null
        return sendMessage(channelId, null, unfurl, builder)
    }

    suspend fun sendDmText(
        userId: String,
        unfurl: Boolean? = false,
        text: String
    ): String? {
        val channelId = openDm(userId) ?: return null
        return sendTextMessage(channelId, text, unfurl)
    }

    suspend fun openView(
        triggerId: String,
        view: com.google.gson.JsonObject
    ): Boolean = openViewForId(triggerId, view) != null

    // opens a modal and returns its view id (or null if it failed), the id is required to update the view later
    suspend fun openViewForId(
        triggerId: String,
        view: com.google.gson.JsonObject
    ): String? = callViewsApi("views.open", RateLimits.VIEWS_OPEN, "trigger $triggerId") {
        addProperty("trigger_id", triggerId)
        add("view", view)
    }

    // pushes a modal on top of the currently opened modal (the trigger id must come from an interaction inside a modal)
    suspend fun pushView(
        triggerId: String,
        view: com.google.gson.JsonObject
    ): String? = callViewsApi("views.push", RateLimits.VIEWS_PUSH, "trigger $triggerId") {
        addProperty("trigger_id", triggerId)
        add("view", view)
    }

    // replaces the content of an already opened modal, this does not need a trigger id
    // low = true queues the update behind all normal updates (used for unimportant updates like progress)
    suspend fun updateView(
        viewId: String,
        view: com.google.gson.JsonObject,
        low: Boolean = false
    ): Boolean = callViewsApi("views.update", RateLimits.VIEWS_UPDATE, "view $viewId", low) {
        addProperty("view_id", viewId)
        add("view", view)
    } != null

    private suspend fun callViewsApi(
        method: String,
        rateLimit: com.fantamomo.slack.approver.utils.RateLimitAvoider,
        target: String,
        low: Boolean = false,
        bodyBuilder: com.google.gson.JsonObject.() -> Unit
    ): String? {
        return try {
            val body = com.google.gson.JsonObject().apply(bodyBuilder)

            val response = rateLimit.withLimit(low = low) {
                SharedData.httpClient.post("$SLACK_API/$method") {
                    bearerAuth(Config.SLACK_BOT_TOKEN)
                    contentType(ContentType.Application.Json)
                    setBody(SharedData.gson.toJson(body))
                }
            }

            val text = response.bodyAsText()
            val json = SharedData.json.parseToJsonElement(text).jsonObject

            if (json["ok"]?.jsonPrimitive?.booleanOrNull != true) {
                logger.error("Failed to call $method for $target: $text")
                return null
            }

            json["view"]?.jsonObject?.get("id")?.jsonPrimitive?.contentOrNull ?: ""
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.error("Error calling $method for $target", e)
            null
        }
    }

    // uninstalls an app from the whole organisation (or only from the given workspaces)
    suspend fun uninstallApp(
        appId: String,
        teamIds: List<String> = emptyList(),
    ): Boolean {
        return try {
            val body = com.google.gson.JsonObject().apply {
                addProperty("app_id", appId)
                if (teamIds.isEmpty()) {
                    addProperty("enterprise_id", SharedData.enterpriseId)
                } else {
                    addProperty("team_ids", teamIds.joinToString(","))
                }
            }

            val response = RateLimits.ADMIN_APPS_UNINSTALL.withLimit {
                SharedData.httpClient.post("$SLACK_API/admin.apps.uninstall") {
                    bearerAuth(Config.SLACK_USER_TOKEN)
                    contentType(ContentType.Application.Json)
                    setBody(SharedData.gson.toJson(body))
                }
            }

            val text = response.bodyAsText()
            val json = SharedData.json.parseToJsonElement(text).jsonObject
            val ok = json["ok"]?.jsonPrimitive?.booleanOrNull == true

            if (!ok) {
                logger.warn("admin.apps.uninstall failed for app $appId: $text")
            }

            ok
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.warn("Could not uninstall app $appId", e)
            false
        }
    }

    // grantedScopes: if not null, only these scopes are approved (all required scopes and the wanted optional ones),
    // otherwise slack grants all requested scopes, including the optional ones
    // see https://docs.slack.dev/admins/managing-app-approvals#approve-optional-scopes
    suspend fun approveApp(
        appId: String,
        teamId: String?,
        enterpriseId: String?,
        requestId: String?,
        grantedScopes: Collection<ScopeIdentity>? = null
    ): Boolean {
        require((teamId != null) != (enterpriseId != null)) { "Either teamId or enterpriseId must be provided, but not both" }
        return try {
            val body = com.google.gson.JsonObject().apply {
                if (teamId != null) {
                    addProperty("team_id", teamId)
                } else {
                    addProperty("enterprise_id", enterpriseId)
                }
                if (requestId != null) {
                    addProperty("request_id", requestId)
                } else {
                    addProperty("app_id", appId)
                }
                if (grantedScopes != null) {
                    // both are always sent: if one is missing, slack would grant all scopes of that token type
                    fun scopesOf(type: String) = grantedScopes
                        .filter { it.tokenType.trim().equals(type, ignoreCase = true) }
                        .joinToString(",") { it.name.trim() }
                    addProperty("bot_scopes", scopesOf("bot"))
                    addProperty("user_scopes", scopesOf("user"))
                }
            }

            val response = RateLimits.ADMIN_APPS_APPROVE.withLimit {
                SharedData.httpClient.post("$SLACK_API/admin.apps.approve") {
                    bearerAuth(Config.SLACK_USER_TOKEN)
                    contentType(ContentType.Application.Json)
                    setBody(SharedData.gson.toJson(body))
                }
            }

            val text = response.bodyAsText()
            val json = SharedData.json.parseToJsonElement(text).jsonObject
            val ok = json["ok"]?.jsonPrimitive?.booleanOrNull == true

            if (!ok) {
                logger.warn("admin.apps.approve failed for $appId: $text")
            }

            ok
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.warn("Could not approve app $appId", e)
            false
        }
    }

    suspend fun cancelAppRequest(
        appId: String,
        teamId: String?,
        enterpriseId: String?,
        requestId: String?
    ): Boolean {
        require((teamId != null) != (enterpriseId != null)) { "Either teamId or enterpriseId must be provided, but not both" }
        return try {
            val body = com.google.gson.JsonObject().apply {
                if (teamId != null) {
                    addProperty("team_id", teamId)
                } else {
                    addProperty("enterprise_id", enterpriseId)
                }
                if (requestId != null) {
                    addProperty("request_id", requestId)
                } else {
                    addProperty("app_id", appId)
                }
            }

            val response = RateLimits.ADMIN_APPS_REQUESTS_CANCEL.withLimit {
                SharedData.httpClient.post("$SLACK_API/admin.apps.requests.cancel") {
                    bearerAuth(Config.SLACK_USER_TOKEN)
                    contentType(ContentType.Application.Json)
                    setBody(SharedData.gson.toJson(body))
                }
            }

            val text = response.bodyAsText()
            val json = SharedData.json.parseToJsonElement(text).jsonObject
            val ok = json["ok"]?.jsonPrimitive?.booleanOrNull == true

            if (!ok) {
                logger.warn("admin.requests.cancel failed for app $appId: $text")
            }

            ok
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.warn("Could not cancel app request $appId ($requestId)", e)
            false
        }
    }

    suspend fun restrictApp(
        appId: String,
        teamId: String?,
        enterpriseId: String?,
        requestId: String?
    ): Boolean {
        require((teamId != null) != (enterpriseId != null)) { "Either teamId or enterpriseId must be provided, but not both" }
        return try {
            val body = com.google.gson.JsonObject().apply {
                if (requestId != null) {
                    addProperty("request_id", requestId)
                } else {
                    addProperty("app_id", appId)
                }
                if (teamId != null) {
                    addProperty("team_id", teamId)
                } else {
                    addProperty("enterprise_id", enterpriseId)
                }
            }

            val response = RateLimits.ADMIN_APPS_RESTRICT.withLimit {
                SharedData.httpClient.post("$SLACK_API/admin.apps.restrict") {
                    bearerAuth(Config.SLACK_USER_TOKEN)
                    contentType(ContentType.Application.Json)
                    setBody(SharedData.gson.toJson(body))
                }
            }

            val text = response.bodyAsText()
            val json = SharedData.json.parseToJsonElement(text).jsonObject
            val ok = json["ok"]?.jsonPrimitive?.booleanOrNull == true

            if (!ok) {
                if (requestId != null && (json["error"] as? JsonPrimitive)?.contentOrNull == "request_already_resolved") {

                    return restrictApp(appId, teamId, enterpriseId, null)
                }
                logger.warn("admin.apps.restrict failed for app $appId: $text")
            }

            ok
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.warn("Could not restrict app $appId", e)
            false
        }
    }

    suspend fun clearResolution(
        appId: String,
        teamId: String? = null,
        enterpriseId: String? = null
    ): Boolean {
        require((teamId != null) != (enterpriseId != null)) { "Either teamId or enterpriseId must be provided, but not both" }
        return try {
            val body = com.google.gson.JsonObject().apply {
                addProperty("app_id", appId)
                if (teamId != null) {
                    addProperty("team_id", teamId)
                } else {
                    addProperty("enterprise_id", enterpriseId)
                }
            }

            val response = RateLimits.ADMIN_APPS_CLEAR_RESOLUTION.withLimit {
                SharedData.httpClient.post("$SLACK_API/admin.apps.clearResolution") {
                    bearerAuth(Config.SLACK_USER_TOKEN)
                    contentType(ContentType.Application.Json)
                    setBody(SharedData.gson.toJson(body))
                }
            }

            val text = response.bodyAsText()
            val json = SharedData.json.parseToJsonElement(text).jsonObject
            val ok = json["ok"]?.jsonPrimitive?.booleanOrNull == true

            if (!ok) {
                logger.warn("admin.apps.clearResolution failed for app $appId: $text")
            }

            ok
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.warn("Could not clear resolution for app $appId", e)
            false
        }
    }

    suspend fun publishView(
        userId: String,
        view: com.google.gson.JsonObject
    ): Boolean {
        return try {
            val body = com.google.gson.JsonObject().apply {
                addProperty("user_id", userId)
                add("view", view)
            }

            val response = RateLimits.VIEWS_PUBLISH.withLimit {
                SharedData.httpClient.post("$SLACK_API/views.publish") {
                    bearerAuth(Config.SLACK_BOT_TOKEN)
                    contentType(ContentType.Application.Json)
                    setBody(SharedData.gson.toJson(body))
                }
            }

            val text = response.bodyAsText()
            val json = SharedData.json.parseToJsonElement(text).jsonObject
            val ok = json["ok"]?.jsonPrimitive?.booleanOrNull == true

            if (!ok) {
                logger.error("Failed to publish view for user $userId: $text")
            }

            ok
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.error("Error publishing view for user $userId", e)
            false
        }
    }

    suspend fun publishHomeView(
        userId: String,
        builder: LayoutBlockDsl.() -> Unit
    ): Boolean {
        var blocks = withBlocks(builder)
        if (blocks.size > MAX_VIEW_BLOCKS) {
            // slack rejects the whole view if it has more than 100 blocks, so cut it and tell the user
            logger.warn("Home view for $userId has ${blocks.size} blocks, only showing the first $MAX_VIEW_BLOCKS")
            blocks = blocks.take(MAX_VIEW_BLOCKS - 1) + withBlocks {
                context { markdownText("_Some entries are not shown, because Slack only allows $MAX_VIEW_BLOCKS blocks._") }
            }
        }
        val view = com.google.gson.JsonObject().apply {
            addProperty("type", "home")
            add("blocks", SharedData.gson.toJsonTree(blocks))
        }
        return publishView(userId, view)
    }

    suspend fun connectViaSocket() {
        require(Config.SLACK_APP_TOKEN.isNotBlank()) {
            "SLACK_APP_TOKEN must be set to use Socket Mode"
        }

        var reconnectDelay = RECONNECT_DELAY_MS

        supervisorScope {
            while (isActive) {
                try {
                    val result = connectSocket(this)

                    reconnectDelay = RECONNECT_DELAY_MS

                    if (result == SocketResult.DISCONNECT) {
                        logger.info("Slack requested a Socket Mode reconnect")
                    } else {
                        logger.info("Slack Socket Mode connection closed")
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    logger.error("Slack Socket Mode connection failed", e)
                }

                if (!isActive) break

                logger.info("Reconnecting to Slack Socket Mode in $reconnectDelay ms")

                delay(reconnectDelay.milliseconds)

                reconnectDelay = (reconnectDelay * 2).coerceAtMost(MAX_RECONNECT_DELAY_MS)
            }
        }
    }

    suspend fun getWorkspaces(): List<String>? {
        return try {
            val response = SharedData.httpClient.get("$SLACK_API/auth.teams.list") {
                bearerAuth(Config.SLACK_BOT_TOKEN)
                parameter("limit", 1000)
            }
            val text = response.bodyAsText()

            val json = SharedData.json.parseToJsonElement(text).jsonObject

            val teams = json["teams"]?.jsonArray?.mapNotNull { it.jsonObject["id"]?.jsonPrimitive?.content }

            teams ?: throw IllegalStateException("Failed to parse Slack workspaces of $text")
        } catch (e: Exception) {
            logger.error("Failed to request Slack workspaces", e)
            null
        }
    }

    private suspend fun connectSocket(
        scope: CoroutineScope
    ): SocketResult {
        val response = try {
            SharedData.httpClient.post("$SLACK_API/apps.connections.open") {
                bearerAuth(Config.SLACK_APP_TOKEN)
            }
        } catch (e: Exception) {
            throw IllegalStateException("Failed to request Slack Socket Mode URL", e)
        }

        val responseText = response.bodyAsText()

        val json = try {
            SharedData.json
                .parseToJsonElement(responseText)
                .jsonObject
        } catch (e: Exception) {
            throw IllegalStateException("Invalid response from apps.connections.open: $responseText", e)
        }

        if (json["ok"]?.jsonPrimitive?.booleanOrNull != true) {
            val error = json["error"]
                ?.jsonPrimitive
                ?.contentOrNull
                ?: "unknown_error"

            throw IllegalStateException("apps.connections.open failed: $error")
        }

        val url = json["url"]
            ?.jsonPrimitive
            ?.contentOrNull
            ?: throw IllegalStateException("apps.connections.open returned no WebSocket URL")

        logger.info("Connecting to Slack Socket Mode")

        return try {
            SharedData.httpClient.webSocket(url) {
                logger.info("Connected to Slack Socket Mode")

                for (frame in incoming) {
                    try {
                        when (frame) {
                            is Frame.Text -> handleSocketMessage(frame.readText(), this, scope)
                            is Frame.Binary -> handleSocketMessage(frame.data.toString(Charsets.UTF_8), this, scope)
                            is Frame.Close -> {
                                val reason = try {
                                    frame.readReason()
                                } catch (e: Exception) {
                                    logger.warn("Failed to read reason from Slack Socket Mode close frame", e)
                                    null
                                }

                                logger.info("Slack Socket Mode closed the connection: $reason")
                                break
                            }

                            is Frame.Ping, is Frame.Pong -> Unit
                        }
                    } catch (e: Exception) {
                        logger.warn("Failed to handle Slack Socket Mode frame of type ${frame::class.java}", e)
                    }
                }
            }

            SocketResult.RECONNECT
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.error("Slack WebSocket connection error", e)
            SocketResult.RECONNECT
        }
    }

    private suspend fun handleSocketMessage(
        text: String,
        session: DefaultClientWebSocketSession,
        scope: CoroutineScope
    ) {
        val json = try {
            SharedData.json
                .parseToJsonElement(text)
                .jsonObject
        } catch (e: Exception) {
            logger.error("Failed to parse Slack WebSocket message: $text", e)
            return
        }

        val type = json["type"]?.jsonPrimitive?.contentOrNull

        when (type) {
            "hello" -> {
                logger.info("Slack Socket Mode handshake completed")
                return
            }

            "disconnect" -> {
                val reason = json["reason"]?.jsonPrimitive?.contentOrNull

                // slack does this regularly (e.g. refresh_requested), it is not a problem
                logger.info("Slack requested a Socket Mode reconnect: $reason")

                try {
                    session.close(CloseReason(CloseReason.Codes.NORMAL, "Slack requested reconnect"))
                } catch (e: Exception) {
                    logger.debug("Failed to close Slack WebSocket cleanly", e)
                }

                return
            }
        }

//        logger.info("Received Slack Socket Mode event: $json")

        val envelopeId = json["envelope_id"]?.jsonPrimitive?.contentOrNull

        if (envelopeId.isNullOrBlank()) {
            logger.debug("Ignoring Slack WebSocket message without envelope_id: $text")
            return
        }

        // errors in a modal (e.g. a rule pattern that matches no scope) can only be shown with the ACK
        val validation = if (type == "interactive") {
            (json["payload"] as? JsonObject)?.let { SlackInteractionHandler.validateViewSubmission(it) }
        } else null

        try {
            val ack = buildJsonObject {
                put("envelope_id", envelopeId)
                if (validation != null) put("payload", validation)
            }

            session.send(Frame.Text(SharedData.json.encodeToString(ack)))
        } catch (e: Exception) {
            logger.error("Failed to ACK Slack envelope $envelopeId", e)
            return
        }

        // the submission was rejected, the modal stays open with the errors
        if (validation != null) return

        scope.launch(Dispatchers.Default) {
            try {
                processSocketEvent(type, json)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.error("Failed to process Slack envelope $envelopeId", e)
            }
        }
    }

    private suspend fun processSocketEvent(
        type: String?,
        json: JsonObject
    ) {
//        logger.info("Received Slack Socket Mode type: $type")

        when (type) {
            "events_api" -> {
                val payload = json["payload"]?.jsonObject ?: return
                val event = payload["event"]?.jsonObject ?: return
                SlackEventDispatcher.handle(event)
            }

            "interactive" -> {
                val payload = json["payload"]?.jsonObject ?: return
                Metrics.incomingSlack.increment()

                try {
                    SlackInteractionHandler.handlePayload(payload)
                } catch (e: Exception) {
                    logger.error("Failed to process Slack interaction", e)
                }
            }

            "slash_commands" -> {
                val payload = json["payload"]?.jsonObject ?: return
                Metrics.incomingSlack.increment()

//                logger.info("Received Slack slash command payload: $payload")

                try {
                    SlackInteractionHandler.handlePayload(payload, type = "slash_commands")
                } catch (e: Exception) {
                    logger.error("Failed to process Slack slash command", e)
                }
            }

            else -> {
                logger.warn("Unhandled Slack Socket Mode type: $type")
            }
        }
    }

    private enum class SocketResult {
        RECONNECT,
        DISCONNECT
    }
}
