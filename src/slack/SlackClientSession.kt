package com.fantamomo.slack.approver.slack

import com.fantamomo.slack.approver.data.Config
import com.fantamomo.slack.approver.data.SharedData
import io.ktor.client.request.*
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import org.slf4j.LoggerFactory
import java.util.concurrent.ConcurrentHashMap

// The Slack web client has two client tokens (xoxc-) with the same session cookie in an Enterprise Grid:
// one for the organisation and one per workspace.
// The undocumented methods only work with one of them, the other answers 'enterprise_is_restricted' or
// 'team_is_restricted'. Same approach as app-radar (SlackClientApi) and slack-apps-info (slack-reader.ts).
enum class ClientSession {
    ENTERPRISE,
    WORKSPACE;

    val other: ClientSession get() = if (this == ENTERPRISE) WORKSPACE else ENTERPRISE
}

object SlackClientSession {
    private val logger = LoggerFactory.getLogger(SlackClientSession::class.java)

    // the token each method needs, methods not listed here try the enterprise token first
    private val PREFERRED = mapOf(
        // organisation wide app data
        "apps.profile.get" to ClientSession.ENTERPRISE,
        "apps.about.info" to ClientSession.ENTERPRISE,
        "users.info" to ClientSession.ENTERPRISE,
        // workspace data: the installed apps, the slash commands and the client websocket belong to one workspace
        "admin.apps.installed.list" to ClientSession.WORKSPACE,
        "client.appCommands" to ClientSession.WORKSPACE,
        "bots.info" to ClientSession.WORKSPACE,
        WEBSOCKET to ClientSession.WORKSPACE,
    )

    private val SWITCH_ERRORS = mapOf(
        "enterprise_is_restricted" to ClientSession.WORKSPACE,
        "team_is_restricted" to ClientSession.ENTERPRISE,
        "not_an_enterprise" to ClientSession.ENTERPRISE,
    )

    const val WEBSOCKET = "websocket"

    // the session that worked for a method after Slack told us to switch
    private val learned = ConcurrentHashMap<String, ClientSession>()

    // only tokens that passed auth.test at startup are used
    @Volatile
    private var valid: Set<ClientSession> = emptySet()

    fun setValid(sessions: Set<ClientSession>) {
        valid = sessions
    }

    fun isValid(session: ClientSession) = session in valid

    fun configuredToken(session: ClientSession): String? = when (session) {
        ClientSession.ENTERPRISE -> Config.SLACK_CLIENT_ENTERPRISE_TOKEN
        ClientSession.WORKSPACE -> Config.SLACK_CLIENT_WORKSPACE_TOKEN
    }.ifBlank { null }

    fun token(session: ClientSession): String? = configuredToken(session)?.takeIf { session in valid }

    // the session to use for a method, null if no client token is usable
    fun sessionFor(method: String): ClientSession? {
        val wanted = learned[method] ?: PREFERRED[method] ?: ClientSession.ENTERPRISE
        return when {
            token(wanted) != null -> wanted
            token(wanted.other) != null -> wanted.other
            else -> null
        }
    }

    // the session to switch to after this error, null if switching does not help
    fun switchFor(method: String, used: ClientSession, error: String?): ClientSession? {
        val next = SWITCH_ERRORS[error] ?: return null
        if (next == used || token(next) == null) return null
        return next
    }

    // remember the session Slack asked for, so the next call uses it directly
    fun remember(method: String, session: ClientSession) {
        if (learned.put(method, session) != session) {
            logger.info("{} uses the {} client token from now on", method, session.name.lowercase())
        }
    }

    fun HttpRequestBuilder.sessionCookie() {
        if (SharedData.rawDCookie) {
            header("Cookie", "d=${Config.SLACK_SESSION_COOKIE}")
        } else {
            cookie("d", Config.SLACK_SESSION_COOKIE)
        }
    }

    // Sends a request with the right client token and switches once to the other token if Slack asks for it.
    // send gets the token and returns the parsed answer (null if the request failed, it is not retried then)
    suspend fun call(method: String, send: suspend (token: String) -> JsonObject?): JsonObject? {
        val session = sessionFor(method) ?: return null
        val json = send(token(session)!!) ?: return null
        if (json.isOk()) return json
        val next = switchFor(method, session, json.errorOrNull()) ?: return json
        val retry = send(token(next)!!) ?: return json
        if (retry.isOk()) remember(method, next)
        return retry
    }

    private fun JsonObject.isOk() = (this["ok"] as? JsonPrimitive)?.booleanOrNull == true
    private fun JsonObject.errorOrNull() = (this["error"] as? JsonPrimitive)?.contentOrNull
}
