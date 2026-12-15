package com.fantamomo.slack.approver.manager

import com.fantamomo.slack.approver.data.Config
import com.fantamomo.slack.approver.data.RateLimits
import com.fantamomo.slack.approver.data.SharedData
import com.fantamomo.slack.approver.slack.SlackClientSession
import com.fantamomo.slack.approver.slack.SlackClientSession.sessionCookie
import com.fantamomo.slack.approver.utils.ExpiringCache
import io.ktor.client.request.*
import io.ktor.client.statement.*
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.*
import org.slf4j.LoggerFactory
import kotlin.time.Duration.Companion.hours

// names and avatars of users, used to post messages as/about a person.
// users.info needs users:read, which the bot token normally lacks, so the client token is preferred (like AppLookup)
object SlackUsers {
    private val logger = LoggerFactory.getLogger(SlackUsers::class.java)

    data class Profile(val id: String, val name: String, val avatarUrl: String?)

    private val cache = ExpiringCache<String, Profile>(maxSize = 500, defaultTtl = 1.hours)

    fun canLoadProfiles(): Boolean = SharedData.validClientTokens || SlackScopes.hasBotScope("users:read")

    // null if the profile can not be loaded (no client token and no users:read, or the user does not exist)
    suspend fun profile(userId: String): Profile? {
        cache[userId]?.let { return it }
        if (!canLoadProfiles()) return null

        val json = try {
            suspend fun send(token: String?): JsonObject {
                val response = RateLimits.USERS_INFO.withLimit {
                    SharedData.httpClient.get("https://slack.com/api/users.info") {
                        parameter("user", userId)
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
            if (SharedData.validClientTokens) SlackClientSession.call("users.info") { send(it) } ?: send(null)
            else send(null)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.info("Could not load the profile of $userId: ${e.message}")
            return null
        }
        if ((json["ok"] as? JsonPrimitive)?.booleanOrNull != true) {
            logger.info("Could not load the profile of $userId: ${(json["error"] as? JsonPrimitive)?.contentOrNull}")
            return null
        }
        val user = json["user"] as? JsonObject ?: return null
        val profile = user["profile"] as? JsonObject
        fun JsonObject?.string(key: String) = (this?.get(key) as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }

        val name = profile.string("display_name") ?: profile.string("real_name") ?: user.string("real_name")
            ?: user.string("name") ?: return null
        val avatar = profile.string("image_192") ?: profile.string("image_72")
        return Profile(userId, name, avatar).also { cache[userId] = it }
    }
}
