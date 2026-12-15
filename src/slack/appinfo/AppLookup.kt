package com.fantamomo.slack.approver.slack.appinfo

import com.fantamomo.slack.approver.data.Config
import com.fantamomo.slack.approver.data.RateLimits
import com.fantamomo.slack.approver.data.SharedData
import com.fantamomo.slack.approver.manager.InstallRequestRepository
import com.fantamomo.slack.approver.slack.SlackClientSession
import com.fantamomo.slack.approver.slack.SlackClientSession.sessionCookie
import io.ktor.client.request.*
import io.ktor.client.statement.*
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.*
import org.slf4j.LoggerFactory

// resolves what a user typed (a bot mention, an app/bot/user id, a request id, a marketplace url or an app name) to an app
//
// People type (and paste) all kinds of things: ids in lower case, links copied from the browser, names with emojis,
// text copied from Slack with invisible characters, a channel instead of a bot, ... so the input is first
// normalized and parsed (parse, no side effects, easy to test) and only then resolved (resolve, database / Slack).
object AppLookup {
    private val logger = LoggerFactory.getLogger(AppLookup::class.java)

    sealed interface Result {
        // requestId is set if the user looked up a request, so the modal can highlight it
        data class Found(val appId: String, val requestId: String? = null) : Result
        data class NotFound(val message: String) : Result
    }

    // what the input looks like, before anything is looked up
    sealed interface Parsed {
        data class RequestId(val id: String) : Parsed
        data class AppId(val id: String) : Parsed
        data class UserId(val id: String) : Parsed
        data class BotId(val id: String) : Parsed
        data class Name(val name: String) : Parsed
        data class Invalid(val message: String) : Parsed
    }

    // all those regexes are matched against the normalized input.
    // Real Slack ids always contain a digit, so "AARDVARK" is a name and not an app id
    private val USER_MENTION = Regex("^<@([UW][A-Z0-9]+)(?:\\|[^>]*)?>$")
    private val CHANNEL_MENTION = Regex("^<#([CGD][A-Z0-9]+)(?:\\|([^>]*))?>$")
    private val SPECIAL_MENTION = Regex("^<!([^>|]+)(?:\\|([^>]*))?>$")
    private val SLACK_LINK = Regex("^<([^>|]+)(?:\\|[^>]*)?>$")
    private val USER_ID = Regex("^[UW](?=[A-Z0-9]*[0-9])[A-Z0-9]{6,}$")
    private val BOT_ID = Regex("^B(?=[A-Z0-9]*[0-9])[A-Z0-9]{6,}$")
    private val APP_ID = Regex("^A(?=[A-Z0-9]*[0-9])[A-Z0-9]{6,}$")
    private val REQUEST_ID = Regex("^Ar(?=[A-Z0-9]*[0-9])[A-Z0-9]{6,}$")

    // e.g. https://slack.com/marketplace/A012L8JFBBR-some-name, https://x.slack.com/apps/A012L8JFBBR or
    // https://api.slack.com/apps/A012L8JFBBR/general (the app settings, copied by the developer)
    private val APP_URL = Regex("""^https?://(?:[^\s/@]+\.)?slack\.com/(?:marketplace|apps)/(A[A-Z0-9]{6,})(?:[-/?#].*)?$""", RegexOption.IGNORE_CASE)

    // e.g. https://slack.com/app_redirect?app=A0CD76JJKU6 (also in our README)
    private val APP_REDIRECT_URL = Regex("""^https?://(?:[^\s/@]+\.)?slack\.com/app_redirect\?(?:.*&)?app=(A[A-Z0-9]{6,})(?:[&#].*)?$""", RegexOption.IGNORE_CASE)

    // everything that is not a control character or a character used by Slack's formatting
    private val NAME = Regex("^@?[^<>`\\p{Cc}]{2,80}$")

    private val INVISIBLE = Regex("[\\u00AD\\u180E\\u200B-\\u200F\\u202A-\\u202E\\u2060-\\u2064\\u2066-\\u206F\\uFEFF]")
    private val QUOTES = listOf("`" to "`", "\"" to "\"", "'" to "'", "“" to "”", "„" to "“", "‘" to "’", "«" to "»")

    private const val MAX_INPUT_LENGTH = 300

    const val USAGE = "Use a bot mention (`@MyApp`), an app id (`A…`), a bot id (`B…`), the user id of the bot (`U…`), " +
            "a request id (`Ar…`), a marketplace link or the name of an app."

    suspend fun resolve(rawInput: String): Result = when (val parsed = parse(rawInput)) {
        is Parsed.Invalid -> Result.NotFound(parsed.message)
        is Parsed.AppId -> Result.Found(parsed.id)
        is Parsed.RequestId -> {
            val request = InstallRequestRepository.getRequest(parsed.id)
            if (request == null) Result.NotFound("There is no request with the id `${parsed.id}`.")
            else Result.Found(request.appId, request.requestId)
        }

        is Parsed.UserId -> resolveUser(parsed.id)
        is Parsed.BotId -> resolveBot(parsed.id)
        is Parsed.Name -> resolveName(parsed.name)
    }

    // removes everything people accidentally copy along with what they mean
    internal fun normalize(rawInput: String): String {
        var input = rawInput
            .replace(INVISIBLE, "")
            .replace(' ', ' ')
            .replace(Regex("\\s+"), " ")
            .trim()
        // quotes and code formatting around the input, possibly nested ("`A0123`")
        repeat(3) {
            val quote = QUOTES.firstOrNull { (open, close) -> input.length > open.length + close.length && input.startsWith(open) && input.endsWith(close) }
                ?: return@repeat
            input = input.substring(quote.first.length, input.length - quote.second.length).trim()
        }
        // a sentence end after an id or a link ("look at A0123456789.")
        if (input.length > 1 && input.last() in ".,;:!?" && !input.dropLast(1).endsWith(".")) {
            val stripped = input.dropLast(1)
            if (parseSingle(stripped) !is Parsed.Name && parseSingle(stripped) !is Parsed.Invalid) input = stripped
        }
        return input
    }

    internal fun parse(rawInput: String): Parsed {
        if (rawInput.length > MAX_INPUT_LENGTH * 4) return Parsed.Invalid("That is a bit long for an app. $USAGE")
        val input = normalize(rawInput)
        if (input.isEmpty()) return Parsed.Invalid("Please tell me which app you want to look up. $USAGE")
        if (input.length > MAX_INPUT_LENGTH) return Parsed.Invalid("That is a bit long for an app. $USAGE")

        val single = parseSingle(input)
        if (single !is Parsed.Name && single !is Parsed.Invalid) return single

        // several words, e.g. "@MyApp please" or "the app A0123456789": use the one id / mention / link in it
        if (input.contains(' ')) {
            val found = input.split(' ')
                .map { parseSingle(it.trim().trimEnd('.', ',', ';', ':', '!', '?')) }
                .filter { it !is Parsed.Name && it !is Parsed.Invalid }
                .distinct()
            if (found.size == 1) return found.single()
            if (found.size > 1) return Parsed.Invalid("I found more than one app in your input, please look up one at a time.")
        }
        return single
    }

    private fun parseSingle(input: String): Parsed {
        if (input.isEmpty()) return Parsed.Invalid("Please tell me which app you want to look up. $USAGE")

        USER_MENTION.matchEntire(input)?.let { return Parsed.UserId(it.groupValues[1]) }
        CHANNEL_MENTION.matchEntire(input)?.let {
            val name = cleanLine(it.groupValues.getOrNull(2), 80)?.let { n -> "#$n" } ?: "<#${it.groupValues[1]}>"
            return Parsed.Invalid("$name is a channel, not an app. Mention the bot instead (`@MyApp`). $USAGE")
        }
        SPECIAL_MENTION.matchEntire(input)?.let {
            val what = if (it.groupValues[1].startsWith("subteam^")) "a user group" else "a special mention"
            return Parsed.Invalid("That is $what, not an app. $USAGE")
        }
        // slack wraps links in <...>, possibly with a label: <https://...|label>
        SLACK_LINK.matchEntire(input)?.let {
            val target = it.groupValues[1]
            if (target.startsWith("mailto:", ignoreCase = true)) return Parsed.Invalid("That is an email address, not an app. $USAGE")
            return parseUrl(target)
        }
        if (input.startsWith("http://", ignoreCase = true) || input.startsWith("https://", ignoreCase = true)) {
            return parseUrl(input)
        }

        // ids are case sensitive in slack, but people type them in lower case, the "r" of request ids is always lower case.
        // Lower case input is only treated as an id if a digit follows the prefix (like in every real id),
        // otherwise names like "arcade1" or "bot2000" would be taken for ids
        if (REQUEST_ID.matches(input)) return Parsed.RequestId(input)
        if (APP_ID.matches(input)) return Parsed.AppId(input)
        if (BOT_ID.matches(input)) return Parsed.BotId(input)
        if (USER_ID.matches(input)) return Parsed.UserId(input)
        if (input.length >= 4 && input.substring(0, 2).equals("ar", ignoreCase = true) && input[2].isDigit()) {
            val requestId = "Ar" + input.substring(2).uppercase()
            if (REQUEST_ID.matches(requestId)) return Parsed.RequestId(requestId)
        }
        if (input.length >= 3 && input[1].isDigit()) {
            val upper = input.uppercase()
            if (APP_ID.matches(upper)) return Parsed.AppId(upper)
            if (BOT_ID.matches(upper)) return Parsed.BotId(upper)
            if (USER_ID.matches(upper)) return Parsed.UserId(upper)
        }

        if (NAME.matches(input)) {
            val name = input.removePrefix("@").trim()
            if (name.length >= 2) return Parsed.Name(name)
        }
        return Parsed.Invalid("I don't understand `${sanitizeForCode(input)}`. $USAGE")
    }

    private fun parseUrl(url: String): Parsed {
        val trimmed = url.trim()
        APP_URL.matchEntire(trimmed)?.let { return Parsed.AppId(it.groupValues[1].uppercase()) }
        APP_REDIRECT_URL.matchEntire(trimmed)?.let { return Parsed.AppId(it.groupValues[1].uppercase()) }
        return Parsed.Invalid(
            "I can only look up Slack links to an app (`slack.com/marketplace/A…`, `slack.com/apps/A…` or `slack.com/app_redirect?app=A…`), " +
                    "not `${sanitizeForCode(trimmed)}`. $USAGE"
        )
    }

    // the input is shown in inline code, a backtick would end it, and it must not be endless
    private fun sanitizeForCode(text: String) = (cleanLine(text, 100) ?: "").replace("`", "'")

    private suspend fun resolveName(name: String): Result {
        val candidates = InstallRequestRepository.findAppIdsByName(name)
        val exact = candidates.filter { cleanLine(it.second)?.equals(name, ignoreCase = true) == true }
        val shownName = sanitizeForCode(name)
        fun list(apps: List<Pair<String, String>>) =
            apps.joinToString("\n") { "• ${esc(cleanLine(it.second, 80) ?: "?")}: `${it.first}`" }
        return when {
            exact.size == 1 -> Result.Found(exact.single().first)
            // several apps with the SAME name: one of them may imitate the other, the reviewer has to choose
            exact.size > 1 -> Result.NotFound(
                ":warning: There are ${exact.size} different apps called `$shownName`, please use one of their ids:\n" + list(exact)
            )

            candidates.size == 1 -> Result.Found(candidates.single().first)
            candidates.isEmpty() -> Result.NotFound(
                "I could not find an app called `$shownName`. Only apps which were requested at least once can be found by name. $USAGE"
            )

            else -> Result.NotFound(
                "There are multiple apps matching `$shownName`, please use one of their ids:\n" + list(candidates)
            )
        }
    }

    private suspend fun resolveUser(userId: String): Result {
        val user = callApi("users.info", "user", userId, RateLimits.USERS_INFO)?.get("user") as? JsonObject
            ?: return Result.NotFound("I could not load the user <@$userId>. Try the app id (`A…`) instead.")

        val profile = user["profile"] as? JsonObject
        val appId = (profile?.get("api_app_id") as? JsonPrimitive)?.contentOrNull?.takeIf { isAppId(it) }
        if (appId != null) return Result.Found(appId)

        val botId = (profile?.get("bot_id") as? JsonPrimitive)?.contentOrNull?.takeIf { it.startsWith('B') }
        if (botId != null) return resolveBot(botId)

        val isBot = (user["is_bot"] as? JsonPrimitive)?.booleanOrNull == true
        val deleted = (user["deleted"] as? JsonPrimitive)?.booleanOrNull == true
        return when {
            isBot && deleted -> Result.NotFound("<@$userId> is a deleted bot, Slack does not tell me which app it belonged to. Try the app id (`A…`) instead.")
            isBot -> Result.NotFound("<@$userId> is a bot, but Slack did not tell me which app it belongs to. Try the app id (`A…`) instead.")
            userId == "USLACKBOT" -> Result.NotFound("Slackbot is built into Slack, it is not an app.")
            else -> Result.NotFound("<@$userId> is a person, not an app.\n\n$USAGE")
        }
    }

    private suspend fun resolveBot(botId: String): Result {
        val bot = callApi("bots.info", "bot", botId, RateLimits.BOTS_INFO)?.get("bot") as? JsonObject
            ?: return Result.NotFound("I could not load the bot `$botId`. Try the app id (`A…`) instead.")
        val appId = (bot["app_id"] as? JsonPrimitive)?.contentOrNull?.takeIf { isAppId(it) }
            ?: return Result.NotFound("The bot `$botId` does not belong to an app (it may be a legacy integration).")
        return Result.Found(appId)
    }

    // the bot token normally lacks users:read, so we prefer the client token (if configured) and fall back to the bot token
    private suspend fun callApi(
        method: String,
        parameterName: String,
        value: String,
        rateLimit: com.fantamomo.slack.approver.utils.RateLimitAvoider
    ): JsonObject? {
        suspend fun send(token: String?): JsonObject {
            val response = rateLimit.withLimit {
                SharedData.httpClient.get("https://slack.com/api/$method") {
                    parameter(parameterName, value)
                    if (token != null) {
                        parameter("token", token)
                        sessionCookie()
                    } else {
                        bearerAuth(Config.SLACK_BOT_TOKEN)
                    }
                }
            }
            return SharedData.json.parseToJsonElement(response.bodyAsText()).jsonObject
        }
        return try {
            val json = if (SharedData.validClientTokens) SlackClientSession.call(method) { send(it) } ?: send(null)
            else send(null)
            if ((json["ok"] as? JsonPrimitive)?.booleanOrNull != true) {
                // mostly wrong input (user_not_found, bot_not_found, ...), not a problem of the program
                logger.info("$method failed for $value: ${json["error"]}")
                null
            } else json
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.warn("Error calling $method for $value", e)
            null
        }
    }
}
